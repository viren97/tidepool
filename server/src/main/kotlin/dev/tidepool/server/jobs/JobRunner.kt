package dev.tidepool.server.jobs

import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStatus
import dev.tidepool.server.store.JobStepRecord
import dev.tidepool.server.store.JobStepRepository
import dev.tidepool.server.store.StepStatus
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** `tidepool.jobs.*`. */
@ConfigurationProperties("tidepool.jobs")
data class JobProperties(
    /** When false nothing is polled; jobs still queue (used by tests and maintenance). */
    val enabled: Boolean = true,
    val maxConcurrent: Int = 8,
    /** A RUNNING job whose lock is older than this belongs to a dead worker and is taken over. */
    val staleAfter: Duration = Duration.ofMinutes(10),
    val retryBackoff: Duration = Duration.ofSeconds(30),
    /** A step running longer than this fails (and is retried like any failure); handlers can set their own. */
    val stepTimeout: Duration = Duration.ofMinutes(30),
)

/** Does the work of one job kind, step by step. Steps must be safe to run again (a retry repeats the failed step). */
interface JobHandler {
    val kind: JobKind

    /** The step names, in order, decided when the job is first claimed. */
    fun steps(job: JobRecord): List<String>

    /** Runs one step. Throw to fail it, or [StepWait] to run it again later. The returned text is stored as the step's detail. */
    fun run(job: JobRecord, step: String): String?

    /** How long [step] may run before it fails; null means [JobProperties.stepTimeout]. */
    fun timeout(step: String): Duration? = null

    /** Called once when the job has failed for good (after its last attempt). */
    fun failed(job: JobRecord, reason: String) {}
}

/** A failure that retrying won't fix (bad input, a failed build): the job fails at once. */
open class PermanentJobFailure(message: String) : RuntimeException(message)

/** Thrown by a step that can't finish yet (e.g. an image build is running): the job is re-queued without using an attempt. */
class StepWait(val retryIn: Duration, val detail: String) : RuntimeException(detail)

class StepTimeout(step: String, after: Duration) : RuntimeException("step '$step' took longer than ${FailureReasons.duration(after)}")

/**
 * Runs jobs from the `jobs` table (backlog E3). A job is claimed with `FOR UPDATE SKIP LOCKED`, so
 * several replicas never take the same one; jobs of one env run one at a time, oldest first. Each
 * job runs on a virtual thread. Steps are stored, so a retried job, or one taken over from a dead
 * worker after [JobProperties.staleAfter], continues from its first step that isn't done.
 */
@Component
class JobRunner(
    private val jdbc: JdbcTemplate,
    private val jobs: JobRepository,
    private val steps: JobStepRepository,
    handlers: List<JobHandler>,
    private val props: JobProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val handlers = handlers.associateBy { it.kind }
    val workerId = "${runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("worker")}-${UUID.randomUUID().toString().take(8)}"
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val slots = Semaphore(props.maxConcurrent)

    /** Claims as many jobs as there are free slots and runs each on a virtual thread. */
    @Scheduled(fixedDelayString = "\${tidepool.jobs.poll-interval:1s}")
    fun poll() {
        if (!props.enabled) return
        while (slots.tryAcquire()) {
            val job = claim()
            if (job == null) {
                slots.release()
                return
            }
            executor.submit {
                try {
                    execute(job)
                } finally {
                    slots.release()
                }
            }
        }
    }

    /** Claims and runs at most one job on the calling thread. Returns it, or null when none is ready. */
    fun runOnce(): JobRecord? = claim()?.also(::execute)

    /** The oldest ready job whose env has no older unfinished job, marked RUNNING for this worker. */
    fun claim(now: Instant = Instant.now()): JobRecord? = jdbc.query(
        """
        UPDATE jobs SET status = 'RUNNING', locked_by = ?, locked_at = ?, attempts = attempts + 1, started_at = coalesce(started_at, ?)
        WHERE id = (
            SELECT j.id FROM jobs j
            WHERE ((j.status = 'QUEUED' AND j.run_after <= ?) OR (j.status = 'RUNNING' AND j.locked_at < ?))
              AND NOT EXISTS (SELECT 1 FROM jobs o WHERE o.namespace = j.namespace AND o.id < j.id AND o.status IN ('QUEUED', 'RUNNING'))
            ORDER BY j.id
            FOR UPDATE SKIP LOCKED
            LIMIT 1
        )
        RETURNING id
        """.trimIndent(),
        { rs, _ -> rs.getLong(1) },
        workerId, ts(now), ts(now), ts(now), ts(now - props.staleAfter),
    ).firstOrNull()?.let { jobs.findById(it).orElse(null) }

    private fun execute(job: JobRecord) {
        val handler = handlers[job.kind]
        if (handler == null) {
            finish(job, JobStatus.FAILED, "No handler for ${job.kind} jobs")
            return
        }
        var current = steps.findByJobIdOrderByPosition(job.id!!)
        if (current.isEmpty()) {
            current = steps.saveAll(handler.steps(job).mapIndexed { i, name -> JobStepRecord(jobId = job.id, position = i + 1, name = name) })
        }
        for (step in current.filter { it.status != StepStatus.DONE && it.status != StepStatus.SKIPPED }) {
            heartbeat(job)
            val running = steps.save(step.copy(status = StepStatus.RUNNING, startedAt = Instant.now(), error = null))
            try {
                val detail = runStep(handler, job, step.name)
                steps.save(running.copy(status = StepStatus.DONE, detail = detail, finishedAt = Instant.now()))
            } catch (w: StepWait) {
                steps.save(running.copy(status = StepStatus.PENDING, detail = w.detail))
                jdbc.update(
                    "UPDATE jobs SET status = 'QUEUED', attempts = attempts - 1, locked_by = NULL, locked_at = NULL, run_after = ? WHERE id = ? AND locked_by = ?",
                    ts(Instant.now() + w.retryIn), job.id, workerId,
                )
                return
            } catch (e: Exception) {
                val reason = FailureReasons.readable(e)
                log.warn("job {} ({} {}) step '{}' failed: {}", job.id, job.kind, job.namespace, step.name, reason)
                steps.save(running.copy(status = StepStatus.FAILED, error = reason, finishedAt = Instant.now()))
                if (e !is PermanentJobFailure && job.attempts < job.maxAttempts) {
                    retry(job, reason)
                } else {
                    finish(job, JobStatus.FAILED, "${step.name}: $reason")
                    runCatching { handler.failed(job, reason) }.onFailure { log.warn("job {} failure hook: {}", job.id, it.message) }
                }
                return
            }
        }
        finish(job, JobStatus.SUCCEEDED, null)
    }

    /**
     * Runs the step on its own virtual thread, bounded by its timeout, refreshing the job's lock meanwhile so a long step
     * isn't mistaken for a dead worker's ([JobProperties.staleAfter]). On timeout the step's thread is interrupted.
     */
    private fun runStep(handler: JobHandler, job: JobRecord, step: String): String? {
        val timeout = handler.timeout(step) ?: props.stepTimeout
        val future = executor.submit<String?> { handler.run(job, step) }
        val deadline = System.nanoTime() + timeout.toNanos()
        val beat = (props.staleAfter.toMillis() / 3).coerceIn(1_000, 60_000)
        while (true) {
            val left = deadline - System.nanoTime()
            if (left <= 0) {
                future.cancel(true)
                throw StepTimeout(step, timeout)
            }
            try {
                return future.get(minOf(left, TimeUnit.MILLISECONDS.toNanos(beat)), TimeUnit.NANOSECONDS)
            } catch (e: TimeoutException) {
                heartbeat(job)
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
    }

    private fun heartbeat(job: JobRecord) {
        jdbc.update("UPDATE jobs SET locked_at = ? WHERE id = ? AND locked_by = ?", ts(Instant.now()), job.id, workerId)
    }

    private fun retry(job: JobRecord, reason: String) {
        val backoff = props.retryBackoff.multipliedBy(1L shl (job.attempts - 1).coerceIn(0, 6))
        jdbc.update(
            "UPDATE jobs SET status = 'QUEUED', locked_by = NULL, locked_at = NULL, error = ?, run_after = ? WHERE id = ? AND locked_by = ?",
            reason, ts(Instant.now() + backoff), job.id, workerId,
        )
    }

    private fun finish(job: JobRecord, status: JobStatus, error: String?) {
        jdbc.update(
            "UPDATE jobs SET status = ?, error = ?, finished_at = ?, locked_by = NULL, locked_at = NULL WHERE id = ? AND locked_by = ?",
            status.name, error, ts(Instant.now()), job.id, workerId,
        )
    }

    private fun ts(i: Instant) = java.sql.Timestamp.from(i)
}
