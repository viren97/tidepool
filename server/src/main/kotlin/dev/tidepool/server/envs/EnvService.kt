package dev.tidepool.server.envs

import dev.tidepool.core.command.CommandParser
import dev.tidepool.core.command.Suggestions
import dev.tidepool.core.env.NamespaceNames
import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.schedule.EnvScheduleState
import dev.tidepool.core.schedule.OffHours
import dev.tidepool.core.schedule.ScheduleEvaluator
import dev.tidepool.core.schedule.ScheduleSettings
import dev.tidepool.core.tide.DataMode
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStatus
import dev.tidepool.server.store.StepStatus
import dev.tidepool.server.store.JobStepRepository
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** A request the API refuses; [message] is shown to the user as is (MVP.md §8 error table). */
class EnvRequestException(val kind: Kind, message: String) : RuntimeException(message) {
    enum class Kind { BAD_REQUEST, NOT_FOUND, CONFLICT, FORBIDDEN }
}

data class ServiceRef(val name: String, val tag: String? = null)

/** `POST /api/v1/envs` (MVP.md §8). `ttl` like `24h`; `data` is `empty` or `seed`. */
data class CreateEnvRequest(
    val services: List<ServiceRef> = emptyList(),
    val name: String? = null,
    val ttl: String? = null,
    val data: String? = null,
    val build: Boolean = false,
    val wait: Boolean = false,
    val schedule: String? = null,
    val recreateMorning: Boolean = false,
)

data class RefreshEnvRequest(val services: List<ServiceRef> = emptyList(), val resetData: Boolean = false, val build: Boolean = false)

data class QueuedJob(val namespace: String, val jobId: Long)

data class EnvSchedule(
    val namespace: String,
    val schedule: String,
    val zone: java.time.ZoneId,
    val recreateMorning: Boolean,
    val keepUntil: Instant?,
    val plan: dev.tidepool.core.schedule.SchedulePlan,
)

/** `keep --tonight` answer: when tonight's destroy is skipped until, and the line to show the user. */
data class Kept(val namespace: String, val keepUntil: Instant, val message: String)

data class StepView(val name: String, val status: String, val detail: String?, val error: String?)

data class JobView(val id: Long, val kind: JobKind, val status: String, val error: String?, val steps: List<StepView>)

data class EnvView(
    val namespace: String,
    val owner: String,
    val status: EnvStatus,
    val statusDetail: String?,
    val schedule: String,
    val recreateMorning: Boolean,
    val keepUntil: Instant?,
    val expiresAt: Instant,
    val createdAt: Instant,
    val services: List<ServiceImage>,
    val urls: List<String>,
    val lastJob: JobView?,
)

/**
 * What the REST API (and later Slack and the UI) does to envs (backlog E6): checks a request, then
 * records it as a queued job for the job runner. Nothing here talks to the cluster.
 */
class EnvService(
    private val envs: EnvRepository,
    private val jobs: JobRepository,
    private val steps: JobStepRepository,
    private val state: EnvState,
    private val tx: TransactionTemplate,
    private val props: TidepoolProperties,
    private val schedules: ScheduleSettings,
    private val events: EventRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun create(user: String, req: CreateEnvRequest): QueuedJob {
        if (req.services.isEmpty()) bad("Name at least one service")
        val ttl = req.ttl?.let(::duration) ?: props.defaults.ttl
        if (ttl > props.defaults.maxTtl) bad("--ttl can be at most ${props.defaults.maxTtl.toHours()}h")
        if (req.schedule != null && schedules.get(req.schedule) == null) {
            bad("Unknown schedule \"${req.schedule}\". Schedules: ${schedules.definitions.keys.sorted().joinToString(", ")}")
        }
        val data = req.data?.let { mode -> DataMode.entries.find { it.name.equals(mode, ignoreCase = true) } ?: bad("--data must be empty or seed") }
        return tx.execute {
            Quotas.refusal(
                mine = envs.findByOwnerAndStatusNotOrderByCreatedAt(user).map { it.namespace },
                total = envs.countByStatusNot(),
                perUser = props.defaults.maxEnvsPerUser,
                overall = props.defaults.maxEnvs,
            )?.let { conflict(it) }
            val ns = req.name?.let { name ->
                NamespaceNames.check(name)?.let { bad(it.message) }
                envs.findById(name).orElse(null)?.takeIf { it.status != EnvStatus.DELETED }?.let { taken ->
                    val other = NamespaceNames.suggestion(name, ::taken)
                    throw EnvRequestException(EnvRequestException.Kind.CONFLICT,
                        "Namespace $name already exists (owner @${taken.owner}). " + (other?.let { "Try $it or pick another --name" } ?: "Pick another --name"))
                }
                name
            } ?: req.services.first().let { first ->
                NamespaceNames.firstFree(NamespaceNames.autoName(user, first.name, first.tag ?: "main"), ::taken)
                    ?: conflict("Every name like ${NamespaceNames.autoName(user, first.name, first.tag ?: "main")} is taken: pick a --name")
            }
            val now = clock.instant()
            val previous = envs.findById(ns).orElse(null)
            envs.save(
                EnvRecord(
                    namespace = ns, owner = user, schedule = req.schedule ?: schedules.default, recreateMorning = req.recreateMorning,
                    expiresAt = now + ttl, createdAt = now, updatedAt = now, version = previous?.version,
                ),
            )
            val params = CreateEnvParams(req.services.map { RequestedService(it.name, it.tag) }, data, req.build, req.wait)
            val job = queue(ns, JobKind.CREATE, params.toJson(), user)
            state.event(ns, "created", "$ns requested by @$user: ${req.services.joinToString(", ") { it.name + (it.tag?.let { t -> ":$t" } ?: "") }}")
            job
        }!!
    }

    fun list(owner: String?): List<EnvView> =
        (owner?.let { envs.findByOwnerAndStatusNotOrderByCreatedAt(it) } ?: envs.findByStatusNotOrderByCreatedAt()).map(::view)

    fun get(ns: String): EnvView = view(live(ns))

    fun refresh(user: String, ns: String, req: RefreshEnvRequest): QueuedJob {
        val env = live(ns)
        if (env.status == EnvStatus.SLEEPING_DESTROYED) conflict("$ns is asleep for the night: use recreate")
        val recipe = state.recipe(ns) ?: conflict("$ns hasn't finished its first deploy yet")
        val params = recipe.refresh(req.services.map { RequestedService(it.name, it.tag) }, req.resetData, req.build)
        return queue(ns, JobKind.REFRESH, params.toJson(), user)
    }

    /** Rebuilds an env destroyed for the night from its recipe: same digests, or the newest images with [latest] (MVP.md §3.5). */
    fun recreate(user: String, ns: String, latest: Boolean): QueuedJob {
        val env = live(ns)
        if (env.status != EnvStatus.SLEEPING_DESTROYED) conflict("$ns is running, not asleep: use refresh")
        val recipe = state.recipe(ns) ?: conflict("$ns has no saved recipe")
        return queue(ns, JobKind.RECREATE, recipe.recreate(latest).toJson(), user)
    }

    fun extend(user: String, ns: String, ttl: String?): QueuedJob {
        live(ns)
        val by = duration(ttl ?: bad("Say how long, like 24h"))
        return queue(ns, JobKind.EXTEND, ExtendParams(by, user).toJson(), user)
    }

    /**
     * `keep --tonight` (MVP.md §3.5): skips the next off-hours destroy, up to `maxKeepsPerUserPerWeek` per user
     * (weeks start Monday in the env's schedule zone). Takes effect at once; the namespace's `keep-until`
     * annotation is written by the next deploy.
     */
    fun keepTonight(user: String, ns: String): Kept = tx.execute {
        val env = live(ns)
        val schedule = schedules.get(env.schedule) ?: conflict("$ns has unknown schedule ${env.schedule}")
        if (schedule.offHours == OffHours.NONE) conflict("$ns is on ${env.schedule}, which never destroys envs at night")
        if (env.status == EnvStatus.SLEEPING_DESTROYED) conflict("$ns is already asleep for the night: use recreate")
        val now = clock.instant()
        val evaluator = ScheduleEvaluator(schedules)
        val state = env.scheduleState()
        val zone = env.scheduleZone(schedule)
        val used = events.countByTypeAndActorAndCreatedAtGreaterThanEqual(KEPT, user, evaluator.weekStart(now, zone))
        evaluator.keepRefusal(used)?.let { conflict(it) }
        val until = evaluator.keepTonightUntil(schedule, state, now)
        if (env.keepUntil != null && env.keepUntil >= until) conflict("$ns is already kept until $until")
        envs.save(env.copy(keepUntil = until, updatedAt = now))
        val text = "$ns kept tonight by @$user, until $until (${used + 1} of ${schedules.maxKeepsPerUserPerWeek} keeps this week)"
        this.state.event(ns, KEPT, text, user)
        Kept(ns, until, text)
    }!!

    /** Remembers the Slack message that tracks the env, so its updates edit that message (MVP.md §7). */
    fun linkSlack(ns: String, channel: String, ts: String, ownerEmail: String? = null, ownerTz: java.time.ZoneId? = null) {
        tx.execute {
            val env = live(ns)
            envs.save(env.copy(slackChannel = channel, slackThreadTs = ts, ownerEmail = ownerEmail ?: env.ownerEmail,
                ownerTz = ownerTz?.id ?: env.ownerTz, updatedAt = clock.instant()))
        }
    }

    /** An env's schedule and its next night (`/tide schedule <ns>`): null plan times mean "not by schedule". */
    fun schedule(ns: String): EnvSchedule {
        val env = live(ns)
        val schedule = schedules.get(env.schedule) ?: conflict("$ns has unknown schedule ${env.schedule}")
        return EnvSchedule(env.namespace, schedule.name, env.scheduleZone(schedule), env.recreateMorning, env.keepUntil,
            ScheduleEvaluator(schedules).plan(schedule, env.scheduleState()))
    }

    /** `/tide schedule <ns> --set S --recreate-morning on|off`: owner or admin; takes effect on the next sweep. */
    fun setSchedule(user: String, ns: String, schedule: String?, recreateMorning: Boolean?): EnvSchedule {
        tx.execute {
            val env = live(ns)
            if (user != env.owner && user !in props.admins) {
                throw EnvRequestException(EnvRequestException.Kind.FORBIDDEN, "Only @${env.owner} or an admin can change $ns's schedule")
            }
            if (schedule != null && schedules.get(schedule) == null) {
                bad("Unknown schedule \"$schedule\". Schedules: ${schedules.definitions.keys.sorted().joinToString(", ")}")
            }
            envs.save(env.copy(schedule = schedule ?: env.schedule, recreateMorning = recreateMorning ?: env.recreateMorning, updatedAt = clock.instant()))
            state.event(ns, "schedule_changed", "$ns schedule set by @$user: ${schedule ?: env.schedule}, recreate-morning ${if (recreateMorning ?: env.recreateMorning) "on" else "off"}", user)
        }
        return schedule(ns)
    }

    /**
     * Runs the env's failed job again from the step that failed (backlog J1b): steps already done are kept, the job
     * gets a fresh set of attempts and build-wait time. Only the env's latest job, so it can't overtake newer ones.
     */
    fun retry(user: String, ns: String): QueuedJob = tx.execute {
        live(ns)
        val job = jobs.findByNamespaceOrderByIdDesc(ns).firstOrNull() ?: conflict("$ns has no jobs to retry")
        if (job.status != JobStatus.FAILED) conflict("Nothing to retry: $ns's last job (${job.kind}) is ${job.status}")
        val failedStep = steps.findByJobIdOrderByPosition(job.id!!).firstOrNull { it.status == StepStatus.FAILED }?.name
        jobs.save(job.copy(status = JobStatus.QUEUED, attempts = 0, error = null, runAfter = clock.instant(), startedAt = null, finishedAt = null,
            lockedBy = null, lockedAt = null))
        state.event(ns, "retried", "$ns: retrying ${job.kind}" + (failedStep?.let { " from step $it" } ?: "") + " (by @$user)", user)
        QueuedJob(ns, job.id)
    }!!

    /** `down` is for the env's owner or an admin (MVP.md §8). */
    fun delete(user: String, ns: String): QueuedJob {
        val env = live(ns)
        if (user != env.owner && user !in props.admins) {
            throw EnvRequestException(EnvRequestException.Kind.FORBIDDEN, "Only @${env.owner} or an admin can delete $ns")
        }
        return queue(ns, JobKind.DELETE, DeleteParams("by @$user").toJson(), user)
    }

    private fun taken(name: String) = envs.findById(name).map { it.status != EnvStatus.DELETED }.orElse(false)

    private fun live(ns: String): EnvRecord =
        envs.findById(ns).orElse(null)?.takeIf { it.status != EnvStatus.DELETED } ?: run {
            val hint = Suggestions.closest(ns, envs.findByStatusNotOrderByCreatedAt().map { it.namespace })
            throw EnvRequestException(EnvRequestException.Kind.NOT_FOUND, "No Tidepool env named $ns." + (hint?.let { " Did you mean $it?" } ?: ""))
        }

    private fun queue(ns: String, kind: JobKind, params: String, user: String): QueuedJob {
        val job = jobs.save(JobRecord(namespace = ns, kind = kind, params = params, requestedBy = user, runAfter = clock.instant()))
        return QueuedJob(ns, job.id!!)
    }

    private fun view(env: EnvRecord): EnvView {
        val history = jobs.findByNamespaceOrderByIdDesc(env.namespace)
        val last = history.firstOrNull()?.let { job ->
            JobView(job.id!!, job.kind, job.status.name, job.error,
                steps.findByJobIdOrderByPosition(job.id).map { StepView(it.name, it.status.name, it.detail, it.error) })
        }
        // The deploy step's detail is the env's URLs (EnvDeployHandler), from its latest successful deploy.
        val urls = history.asSequence().filter { it.kind in DEPLOY_KINDS }
            .mapNotNull { job -> steps.findByJobIdOrderByPosition(job.id!!).find { it.name == EnvDeployHandler.DEPLOY && it.status.name == "DONE" } }
            .firstOrNull()?.detail?.split(' ')?.filter { it.isNotBlank() }.orEmpty()
        return EnvView(env.namespace, env.owner, env.status, env.statusDetail, env.schedule, env.recreateMorning, env.keepUntil,
            env.expiresAt, env.createdAt, state.recipe(env.namespace)?.services.orEmpty(), urls, last)
    }

    private fun duration(text: String): Duration =
        CommandParser.parseDuration(text) ?: bad("\"$text\" isn't a duration: use minutes, hours or days like 30m, 24h, 7d")

    private fun bad(message: String): Nothing = throw EnvRequestException(EnvRequestException.Kind.BAD_REQUEST, message)
    private fun conflict(message: String): Nothing = throw EnvRequestException(EnvRequestException.Kind.CONFLICT, message)

    companion object {
        const val KEPT = "kept"
        private val DEPLOY_KINDS = setOf(JobKind.CREATE, JobKind.REFRESH, JobKind.RECREATE)
    }
}
