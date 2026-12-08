package dev.tidepool.server.envs

import dev.tidepool.core.resolve.InfraMerger
import dev.tidepool.core.resolve.ResolveException
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.resolve.ServiceResolver
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.EnvMeta
import dev.tidepool.server.deployer.RouteManifests
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildProgress
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.jobs.JobHandler
import dev.tidepool.server.jobs.PermanentJobFailure
import dev.tidepool.server.jobs.StepWait
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Something the user must fix; the message is shown as is. Not retried. */
class EnvJobException(message: String) : PermanentJobFailure(message)

/**
 * Jobs that (re)deploy an env (MVP.md §4.2, backlog E4/E5): CREATE, REFRESH and RECREATE share the steps
 * `resolve` → `images` (with `WAITING_FOR_BUILD` while a GitHub build runs) → `deploy` → `ready`.
 * Each step can run again on a retry or after a restart.
 */
class EnvDeployHandler(
    override val kind: JobKind,
    private val tideFiles: TideFileSource,
    private val registry: ImageRegistry,
    private val builds: BuildTracker,
    private val dispatcher: BuildDispatcher,
    private val deployer: EnvDeployer,
    private val state: EnvState,
    private val baseDomain: String,
    private val clock: Clock = Clock.systemUTC(),
    private val buildPollInterval: Duration = Duration.ofSeconds(15),
    private val urlScheme: String = "https",
) : JobHandler {
    init {
        require(kind in setOf(JobKind.CREATE, JobKind.REFRESH, JobKind.RECREATE)) { "$kind is not a deploy job" }
    }

    /** REFRESH keeps the env usable while it runs: its status stays `UPDATING`. */
    private val updating get() = kind == JobKind.REFRESH

    override fun steps(job: JobRecord) = listOf(RESOLVE, IMAGES, DEPLOY, READY)

    override fun run(job: JobRecord, step: String): String? {
        val params = CreateEnvParams.fromJson(job.params)
        val ns = job.namespace
        return when (step) {
            RESOLVE -> {
                state.setStatus(ns, if (updating) EnvStatus.UPDATING else EnvStatus.RESOLVING)
                resolve(params).joinToString(", ") { "${it.name}:${it.tag}" }
            }
            IMAGES -> images(job, params, resolve(params))
            DEPLOY -> deploy(job, params)
            READY -> ready(job, params)
            else -> error("unknown step $step")
        }
    }

    override fun failed(job: JobRecord, reason: String) {
        val stage = state.env(job.namespace).status
        state.setStatus(job.namespace, EnvStatus.FAILED, reason)
        state.event(job.namespace, "failed", "${job.namespace} failed at $stage: $reason")
    }

    private fun resolve(params: CreateEnvParams): List<ResolvedService> = try {
        ServiceResolver(tideFiles).resolve(params.services)
    } catch (e: ResolveException) {
        throw EnvJobException(e.message!!)
    }

    /** Every service needs its tag in the registry; a running build is waited for, `--build` starts one. */
    private fun images(job: JobRecord, params: CreateEnvParams, services: List<ResolvedService>): String {
        val images = mutableListOf<ServiceImage>()
        val waiting = mutableListOf<String>()
        for (svc in services) {
            val tide = svc.tide
            params.pinned[svc.name]?.let { pinned ->
                images += ServiceImage(svc.name, svc.tag, pinned)
                continue
            }
            val digest = registry.digest(tide.image, svc.tag)
            val run = builds.findRun(tide.github.repo, tide.github.workflow, svc.tag)
            val progress = run?.let { builds.progress(tide.github.repo, it, clock.instant()) }
            val building = progress?.state in setOf(BuildProgress.State.QUEUED, BuildProgress.State.IN_PROGRESS)
            when {
                digest != null && building && params.wait ->
                    waiting += "${svc.name}:${svc.tag} ${progress!!.summary()} · ${progress.url}"
                digest != null -> {
                    if (building) state.event(job.namespace, "warning", "${svc.name}:${svc.tag} has a newer build in progress, using $digest; add --wait to wait for it")
                    images += ServiceImage(svc.name, svc.tag, digest)
                }
                progress == null && params.build && svc.requested && !dispatched(job, svc) -> {
                    dispatcher.dispatch(tide.github.repo, tide.github.workflow, svc.tag)
                    dispatches.getOrPut(job.id ?: -1) { ConcurrentHashMap.newKeySet() } += svc.name
                    state.event(job.namespace, "build_started", "Started a build of ${svc.name}:${svc.tag}")
                    waiting += "${svc.name}:${svc.tag} build requested"
                }
                progress == null && dispatched(job, svc) -> waiting += "${svc.name}:${svc.tag} build requested"
                progress == null -> throw EnvJobException(
                    "No image and no build for ${svc.name}:${svc.tag}. Retry with --build" + newest(tide.image),
                )
                progress.state == BuildProgress.State.FAILED -> throw EnvJobException("${svc.name}: ${progress.summary()} · ${progress.url}")
                progress.state == BuildProgress.State.SUCCEEDED ->
                    waiting += "${svc.name}:${svc.tag} build finished, waiting for the image" // pushed after the run reports success
                else -> waiting += "${svc.name}:${svc.tag} ${progress.summary()} · ${progress.url}"
            }
        }
        if (waiting.isNotEmpty()) {
            val timeout = services.maxOf { parseDuration(it.tide.build.timeout) }
            val started = job.startedAt ?: clock.instant()
            if (Duration.between(started, clock.instant()) > timeout) {
                throw EnvJobException("Gave up waiting for builds after ${timeout.toMinutes()} min: ${waiting.joinToString("; ")}")
            }
            val detail = waiting.joinToString("; ")
            if (state.env(job.namespace).status != EnvStatus.WAITING_FOR_BUILD) {
                state.event(job.namespace, "waiting_for_build", "${job.namespace} waiting for ${detail}")
            }
            state.setStatus(job.namespace, EnvStatus.WAITING_FOR_BUILD, detail)
            throw StepWait(buildPollInterval, detail)
        }
        state.saveRecipe(job.namespace, Recipe(images, params.data))
        return images.joinToString(", ")
    }

    /**
     * Builds this worker already started per job, so the step's next pass doesn't start them again in the
     * few seconds before GitHub lists the new run. After a restart that window could repeat a dispatch once.
     */
    private val dispatches = ConcurrentHashMap<Long, MutableSet<String>>()

    private fun dispatched(job: JobRecord, svc: ResolvedService) = svc.name in dispatches[job.id ?: -1].orEmpty()

    private fun deploy(job: JobRecord, params: CreateEnvParams): String {
        val ns = job.namespace
        val recipe = state.recipe(ns) ?: error("no recipe for $ns")
        val services = resolve(params)
        val env = state.env(ns)
        state.setStatus(ns, if (updating) EnvStatus.UPDATING else EnvStatus.PROVISIONING)
        if (params.resetData) deployer.resetData(ns)
        val request = DeployRequest(
            meta = EnvMeta(ns, env.owner, env.expiresAt, recipe.services, env.schedule, env.recreateMorning, env.keepUntil,
                env.slackChannel?.let { c -> env.slackThreadTs?.let { "$c/$it" } }),
            services = services,
            infra = InfraMerger.merge(services, recipe.data),
            digests = recipe.digests(),
            postgresPassword = deployer.postgresPassword(ns),
        )
        deployer.deploy(request) { p ->
            if (p.state == DeployProgress.State.STARTED) {
                val status = when {
                    updating -> EnvStatus.UPDATING
                    p.step in setOf("namespace", "postgres", "kafka", "redis") -> EnvStatus.PROVISIONING
                    else -> EnvStatus.DEPLOYING
                }
                state.setStatus(ns, status, p.step)
            }
        }
        return services.filter { it.tide.expose && it.tide.port != null }.joinToString(" ") { RouteManifests.url(it.name, ns, baseDomain, urlScheme) }
    }

    private fun ready(job: JobRecord, params: CreateEnvParams): String {
        val ns = job.namespace
        state.setStatus(ns, EnvStatus.READY)
        val (type, text) = when (kind) {
            JobKind.REFRESH -> "refreshed" to "$ns " + changes(params.previous, state.recipe(ns)?.services.orEmpty())
            JobKind.RECREATE -> {
                state.wokeUp(ns, clock.instant())
                "recreated" to "$ns recreated, ready at ${clock.instant()}"
            }
            else -> {
                val took = Duration.between(state.env(ns).createdAt, clock.instant())
                "ready" to "$ns ready in ${took.toMinutes()}m${"%02d".format(took.toSecondsPart())}s"
            }
        }
        state.event(ns, type, text)
        return text
    }

    /** `orders-api → sha-77aa001` style list of what a refresh changed (MVP.md §7). */
    private fun changes(before: List<ServiceImage>, after: List<ServiceImage>): String {
        val old = before.associateBy { it.name }
        val changed = after.filter { old[it.name]?.digest != it.digest }
        return if (changed.isEmpty()) "redeployed, no image changes" else changed.joinToString(", ") { "${it.name} → ${it.tag}@${it.digest.take(19)}" }
    }

    private fun newest(image: String): String {
        val tags = runCatching { registry.recentTags(image, 3).map { it.tag } }.getOrDefault(emptyList())
        return if (tags.isEmpty()) "" else ". Newest tags: ${tags.joinToString(", ")}"
    }

    companion object {
        const val RESOLVE = "resolve"
        const val IMAGES = "images"
        const val DEPLOY = "deploy"
        const val READY = "ready"

        fun parseDuration(s: String): Duration {
            val n = s.dropLast(1).toLong()
            return when (s.last()) { 's' -> Duration.ofSeconds(n); 'm' -> Duration.ofMinutes(n); else -> Duration.ofHours(n) }
        }
    }
}
