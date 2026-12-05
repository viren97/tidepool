package dev.tidepool.server.schedule

import dev.tidepool.core.schedule.EnvScheduleState
import dev.tidepool.core.schedule.ScheduleEvaluator
import dev.tidepool.core.schedule.ScheduleSettings
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.json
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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** SLEEP params: when the morning recreate is due (null: none) and the zone to show it in. */
data class SleepParams(val recreateAt: Instant? = null, val zone: String = "UTC") {
    fun toJson(): String = json.writeValueAsString(this)
}

interface OffHoursStore {
    fun liveEnvs(): List<EnvRecord>
    fun sleepQueued(namespace: String): Boolean
    fun warnedSince(namespace: String, since: Instant): Boolean
    fun queueSleep(namespace: String, params: SleepParams)
    /** A RECREATE is queued or running, or one was queued at or after [since] (tried already this morning). */
    fun recreateTried(namespace: String, since: Instant): Boolean
    fun queueRecreate(namespace: String, params: String)
}

class JdbcOffHoursStore(private val envs: EnvRepository, private val jobs: JobRepository, private val events: EventRepository) : OffHoursStore {
    override fun liveEnvs() = envs.findByStatusNotOrderByCreatedAt()
    override fun sleepQueued(namespace: String) =
        jobs.existsByNamespaceAndKindAndStatusIn(namespace, JobKind.SLEEP, listOf(JobStatus.QUEUED, JobStatus.RUNNING))
    override fun warnedSince(namespace: String, since: Instant) =
        events.existsByNamespaceAndTypeAndCreatedAtGreaterThanEqual(namespace, OffHoursScheduler.WARNING, since)
    override fun queueSleep(namespace: String, params: SleepParams) {
        jobs.save(JobRecord(namespace = namespace, kind = JobKind.SLEEP, params = params.toJson(), requestedBy = "tidepool"))
    }
    override fun recreateTried(namespace: String, since: Instant) =
        jobs.existsByNamespaceAndKindAndStatusIn(namespace, JobKind.RECREATE, listOf(JobStatus.QUEUED, JobStatus.RUNNING)) ||
            jobs.existsByNamespaceAndKindAndCreatedAtGreaterThanEqual(namespace, JobKind.RECREATE, since)
    override fun queueRecreate(namespace: String, params: String) {
        jobs.save(JobRecord(namespace = namespace, kind = JobKind.RECREATE, params = params, requestedBy = "tidepool"))
    }
}

/**
 * Off-hours schedule (MVP.md §3.5, backlog E9). Every minute, for each awake env: from `warnBefore` until the
 * destroy time, one `offhours_warning` event; at the destroy time, a SLEEP job (namespace deleted, recipe kept,
 * `SLEEPING_DESTROYED`). The plan counts from when the env last came up, so a recreated env lives until the
 * next night, and `keep --tonight` pushes it a night further.
 */
class OffHoursScheduler(
    private val store: OffHoursStore,
    private val state: EnvState,
    private val settings: ScheduleSettings,
    private val jobs: JobProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val evaluator = ScheduleEvaluator(settings)

    @Scheduled(fixedDelayString = "\${tidepool.reaper.interval:60s}", initialDelayString = "\${tidepool.reaper.interval:60s}")
    fun tick() {
        if (!jobs.enabled) return
        try {
            sweep()
        } catch (e: Exception) {
            log.warn("Off-hours sweep failed; next try in a minute", e)
        }
    }

    fun sweep() {
        val now = clock.instant()
        for (env in store.liveEnvs()) {
            if (env.status == EnvStatus.DELETING) continue
            val schedule = settings.get(env.schedule) ?: continue.also { log.warn("{} has unknown schedule {}", env.namespace, env.schedule) }
            val plan = evaluator.plan(schedule, EnvScheduleState(env.awakeSince ?: env.createdAt, env.expiresAt, env.keepUntil, env.recreateMorning))
            if (env.status == EnvStatus.SLEEPING_DESTROYED) {
                morning(env, plan.recreateAt, now)
                continue
            }
            val destroyAt = plan.destroyAt ?: continue
            val zone = schedule.timezone ?: ZoneId.of("UTC")
            val ns = env.namespace
            when {
                now >= destroyAt -> if (!store.sleepQueued(ns)) store.queueSleep(ns, SleepParams(plan.recreateAt, zone.id))
                plan.warnAt != null && now >= plan.warnAt && !store.warnedSince(ns, plan.warnAt!!) ->
                    state.event(ns, WARNING, "$ns will be destroyed at ${time(destroyAt, zone)} (off-hours)")
            }
        }
    }

    /** `--recreate-morning`: rebuild from the recipe's digests `recreateLead` before work starts (MVP.md §3.5). */
    private fun morning(env: EnvRecord, recreateAt: Instant?, now: Instant) {
        // Once per morning: a failed recreate isn't retried by the schedule (the env shows FAILED instead).
        if (recreateAt == null || now < recreateAt || store.recreateTried(env.namespace, recreateAt)) return
        val recipe = state.recipe(env.namespace) ?: return log.warn("{} has no recipe to recreate from", env.namespace)
        store.queueRecreate(env.namespace, recipe.recreate(latest = false).toJson())
    }

    companion object {
        const val WARNING = "offhours_warning"
        private val hhmm = DateTimeFormatter.ofPattern("HH:mm z")

        fun time(at: Instant, zone: ZoneId): String = hhmm.format(at.atZone(zone))
    }
}
