package dev.tidepool.server.jobs

import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStatus
import dev.tidepool.server.store.JobStepRepository
import dev.tidepool.server.store.StepStatus
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** The job runner against Postgres (backlog E3). Polling is off; tests drive `runOnce`/`claim` directly. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false", "tidepool.jobs.retry-backoff=0s"])
@Import(PostgresTestConfig::class, JobRunnerIT.Handlers::class)
@Tag("integration")
class JobRunnerIT @Autowired constructor(
    private val runner: JobRunner,
    private val envs: EnvRepository,
    private val jobs: JobRepository,
    private val steps: JobStepRepository,
    private val jdbc: JdbcTemplate,
    private val tx: TransactionTemplate,
    private val handler: ScriptedHandler,
    private val props: JobProperties,
) {
    /** CREATE jobs run steps a, b, c; [failures] makes a step throw that many times. */
    class ScriptedHandler : JobHandler {
        override val kind = JobKind.CREATE
        val ran = mutableListOf<String>()
        val failures = mutableMapOf<String, Int>()
        override fun steps(job: JobRecord) = listOf("a", "b", "c")
        override fun run(job: JobRecord, step: String): String {
            ran += "${job.namespace}/$step"
            val left = failures[step] ?: 0
            if (left > 0) {
                failures[step] = left - 1
                error("boom in $step")
            }
            return "ok $step"
        }
    }

    @TestConfiguration
    class Handlers {
        @Bean
        fun scripted() = ScriptedHandler()
    }

    @BeforeEach
    @AfterEach
    fun clean() {
        jdbc.update("DELETE FROM job_steps")
        jdbc.update("DELETE FROM jobs")
        jdbc.update("DELETE FROM events")
        jdbc.update("DELETE FROM env_recipes")
        jdbc.update("DELETE FROM envs")
        handler.ran.clear()
        handler.failures.clear()
    }

    private fun job(ns: String, kind: JobKind = JobKind.CREATE): JobRecord {
        if (!envs.existsById(ns)) envs.save(EnvRecord(namespace = ns, owner = "asha", schedule = "office-ist", expiresAt = Instant.now().plus(1, ChronoUnit.DAYS)))
        return jobs.save(JobRecord(namespace = ns, kind = kind))
    }

    @Test
    fun `runs every step and succeeds`() {
        val j = job("jobs-1")
        runner.runOnce()
        assertEquals(listOf("jobs-1/a", "jobs-1/b", "jobs-1/c"), handler.ran)
        val done = jobs.findById(j.id!!).get()
        assertEquals(JobStatus.SUCCEEDED, done.status)
        assertEquals(1, done.attempts)
        assertEquals(listOf("ok a", "ok b", "ok c"), steps.findByJobIdOrderByPosition(j.id!!).map { it.detail })
        assertNull(runner.runOnce())
    }

    @Test
    fun `a failed step is retried and the job resumes from it`() {
        val j = job("jobs-2")
        handler.failures["b"] = 1
        runner.runOnce()
        val queued = jobs.findById(j.id!!).get()
        assertEquals(JobStatus.QUEUED, queued.status)
        assertEquals("boom in b", queued.error)
        assertEquals(listOf(StepStatus.DONE, StepStatus.FAILED, StepStatus.PENDING), steps.findByJobIdOrderByPosition(j.id!!).map { it.status })

        runner.runOnce()
        assertEquals(listOf("jobs-2/a", "jobs-2/b", "jobs-2/b", "jobs-2/c"), handler.ran)
        assertEquals(JobStatus.SUCCEEDED, jobs.findById(j.id!!).get().status)
        assertEquals(2, jobs.findById(j.id!!).get().attempts)
    }

    @Test
    fun `gives up after max attempts`() {
        val j = job("jobs-3")
        handler.failures["a"] = 99
        repeat(3) { runner.runOnce() }
        val failed = jobs.findById(j.id!!).get()
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals("a: boom in a", failed.error)
        assertNull(runner.runOnce())
    }

    @Test
    fun `a job left RUNNING by a dead worker is taken over after it goes stale`() {
        val j = job("jobs-4")
        jdbc.update("UPDATE jobs SET status = 'RUNNING', locked_by = 'dead', locked_at = now() - interval '1 hour', attempts = 1 WHERE id = ?", j.id)
        val stepId = steps.saveAll(listOf("a", "b", "c").mapIndexed { i, n -> dev.tidepool.server.store.JobStepRecord(jobId = j.id!!, position = i + 1, name = n) }).first().id
        jdbc.update("UPDATE job_steps SET status = 'DONE' WHERE id = ?", stepId)

        runner.runOnce()
        assertEquals(listOf("jobs-4/b", "jobs-4/c"), handler.ran)
        assertEquals(JobStatus.SUCCEEDED, jobs.findById(j.id!!).get().status)
    }

    @Test
    fun `a fresh RUNNING job is not taken`() {
        val j = job("jobs-5")
        jdbc.update("UPDATE jobs SET status = 'RUNNING', locked_by = 'alive', locked_at = now() WHERE id = ?", j.id)
        assertNull(runner.claim())
    }

    @Test
    fun `jobs of one env run oldest first, one at a time`() {
        val first = job("jobs-6")
        job("jobs-6", JobKind.DELETE)
        val other = job("jobs-7")
        assertEquals(first.id, runner.claim()!!.id)
        // jobs-6's second job waits for the first; jobs-7 is free.
        assertEquals(other.id, runner.claim()!!.id)
        assertNull(runner.claim())
    }

    @Test
    fun `concurrent claims never take the same job`() {
        repeat(6) { job("jobs-c$it") }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        val claimed = (1..6).map { pool.submit<Long?> { start.await(); tx.execute { runner.claim()?.id } } }
        start.countDown()
        val ids = claimed.map { it.get() }
        pool.shutdown()
        assertTrue(ids.all { it != null })
        assertEquals(6, ids.toSet().size)
    }

    @Test
    fun `unknown kind fails the job`() {
        // A runner that only knows CREATE, so this doesn't depend on which handlers the app registers.
        val createOnly = JobRunner(jdbc, jobs, steps, listOf(handler), props)
        val j = job("jobs-8", JobKind.EXTEND)
        createOnly.runOnce()
        val failed = jobs.findById(j.id!!).get()
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals("No handler for EXTEND jobs", failed.error)
        assertNotEquals(null, failed.finishedAt)
    }
}
