package dev.tidepool.server.envs

import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStatus
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** What the reaper reads and writes. JDBC in the server, in memory in tests. */
interface ReaperStore {
    /** Envs that aren't `DELETED`. */
    fun liveEnvs(): List<EnvRecord>
    fun deleteQueued(namespace: String): Boolean
    fun warnedSince(namespace: String, since: Instant): Boolean
    fun queueDelete(namespace: String, reason: String)
}

class JdbcReaperStore(private val envs: EnvRepository, private val jobs: JobRepository, private val events: EventRepository) : ReaperStore {
    override fun liveEnvs() = envs.findByStatusNotOrderByCreatedAt()
    override fun deleteQueued(namespace: String) =
        jobs.existsByNamespaceAndKindAndStatusIn(namespace, JobKind.DELETE, listOf(JobStatus.QUEUED, JobStatus.RUNNING))
    override fun warnedSince(namespace: String, since: Instant) =
        events.existsByNamespaceAndTypeAndCreatedAtGreaterThanEqual(namespace, TtlReaper.EXPIRING, since)
    override fun queueDelete(namespace: String, reason: String) {
        jobs.save(JobRecord(namespace = namespace, kind = JobKind.DELETE, params = DeleteParams(reason).toJson(), requestedBy = "tidepool"))
    }
}

/**
 * TTL reaper (MVP.md §2, §7; backlog E8). Every minute: an env within [warnBefore] of its TTL gets one
 * `expiring` event (again after an `extend` moves the TTL); an env past its TTL gets an `expired` event and
 * a DELETE job, which posts `deleted (TTL)` when done.
 */
class TtlReaper(
    private val store: ReaperStore,
    private val state: EnvState,
    private val jobs: JobProperties,
    private val warnBefore: Duration = Duration.ofHours(1),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Off together with the job runner (tests, maintenance), so nothing queues work no one runs. */
    @Scheduled(fixedDelayString = "\${tidepool.reaper.interval:60s}", initialDelayString = "\${tidepool.reaper.interval:60s}")
    fun tick() {
        if (!jobs.enabled) return
        try {
            sweep()
        } catch (e: Exception) {
            log.warn("TTL sweep failed; next try in a minute", e)
        }
    }

    fun sweep() {
        val now = clock.instant()
        for (env in store.liveEnvs()) {
            if (env.status == EnvStatus.DELETING) continue
            val ns = env.namespace
            when {
                env.expiresAt <= now -> if (!store.deleteQueued(ns)) {
                    state.event(ns, EXPIRED, "$ns reached its TTL; deleting")
                    store.queueDelete(ns, "TTL")
                }
                env.expiresAt - warnBefore <= now && !store.warnedSince(ns, env.expiresAt - warnBefore) ->
                    state.event(ns, EXPIRING, "$ns expires in ${left(Duration.between(now, env.expiresAt))}")
            }
        }
    }

    private fun left(d: Duration): String {
        val minutes = (d.toSeconds() + 59) / 60
        return if (minutes >= 60 && minutes % 60 == 0L) "${minutes / 60}h" else "${minutes}m"
    }

    companion object {
        const val EXPIRING = "expiring"
        const val EXPIRED = "expired"
    }
}
