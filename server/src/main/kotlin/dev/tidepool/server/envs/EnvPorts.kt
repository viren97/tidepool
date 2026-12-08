package dev.tidepool.server.envs

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.tide.DataMode
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue

/** Params of the deploy jobs (CREATE, REFRESH, RECREATE), as JSON in `jobs.params` (MVP.md §8). */
data class CreateEnvParams(
    val services: List<RequestedService>,
    val data: DataMode? = null,
    val build: Boolean = false,
    val wait: Boolean = false,
    /** Digests to use as they are, skipping the registry (RECREATE from a saved recipe). */
    val pinned: Map<String, String> = emptyMap(),
    /** Empty the env's databases before deploying (`refresh --reset-data`). */
    val resetData: Boolean = false,
    /** The images before a REFRESH, to report what changed. */
    val previous: List<ServiceImage> = emptyList(),
) {
    fun toJson(): String = json.writeValueAsString(this)

    companion object {
        fun fromJson(text: String): CreateEnvParams = json.readValue(text)
    }
}

/** What an env is rebuilt from (MVP.md §3.5): exact images and the data mode. */
data class Recipe(val services: List<ServiceImage>, val data: DataMode?) {
    fun digests() = services.associate { it.name to it.digest }

    /**
     * REFRESH params (MVP.md §8 `refresh <ns> [svc:tag…]`): every service at its current tag, or the tag
     * given, looked up again in the registry so a moving tag picks up its newest image.
     */
    fun refresh(overrides: List<RequestedService>, resetData: Boolean, build: Boolean): CreateEnvParams {
        val tags = services.associate { it.name to it.tag } + overrides.filter { it.tag != null }.associate { it.name to it.tag!! }
        return CreateEnvParams(tags.map { (name, tag) -> RequestedService(name, tag) }, data, build, resetData = resetData, previous = services)
    }

    /** RECREATE params: the same images by digest, or with [latest] the newest image for each tag (MVP.md §3.5). */
    fun recreate(latest: Boolean): CreateEnvParams = CreateEnvParams(
        services.map { RequestedService(it.name, it.tag) }, data,
        pinned = if (latest) emptyMap() else digests(), previous = services,
    )
}

internal val json: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

/** Env rows, status and events, as the env jobs need them. JDBC in the server, in memory in tests. */
/** What the schedule evaluator needs to know about an env. */
fun EnvRecord.scheduleState() = dev.tidepool.core.schedule.EnvScheduleState(
    awakeSince ?: createdAt, expiresAt, keepUntil, recreateMorning, ownerTz?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() },
)

/** The zone an env's schedule runs in: the schedule's own, else the requester's, else UTC. */
fun EnvRecord.scheduleZone(schedule: dev.tidepool.core.schedule.ScheduleDefinition): java.time.ZoneId =
    schedule.timezone ?: scheduleState().requesterZone ?: java.time.ZoneOffset.UTC

interface EnvState {
    fun env(namespace: String): EnvRecord
    fun setStatus(namespace: String, status: EnvStatus, detail: String? = null)
    /** Records a lifecycle event (MVP.md §7). */
    fun event(namespace: String, type: String, message: String)

    /** An event done by a person (who is stored as its actor). */
    fun event(namespace: String, type: String, message: String, actor: String?) = event(namespace, type, message)
    fun saveRecipe(namespace: String, recipe: Recipe)
    fun recipe(namespace: String): Recipe?
    fun setExpiry(namespace: String, expiresAt: Instant)
    /** Status `DELETED` with `deleted_at` now. */
    fun markDeleted(namespace: String)
    /** The env came back up (recreated): the off-hours plan counts from [at]. */
    fun wokeUp(namespace: String, at: Instant)
}

/** Applies an env to the cluster. The server uses the fabric8 `Deployer`. */
interface EnvDeployer {
    fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit)

    /** The env's Postgres password: the one already in the cluster, or a new one. Must not change once set. */
    fun postgresPassword(namespace: String): String

    /** Drops the env's Postgres data, so the next deploy starts from empty databases. */
    fun resetData(namespace: String)

    /** Deletes the namespace and waits until it's gone. Only Tidepool-managed namespaces. */
    fun deleteNamespace(namespace: String)

    /** Sets annotations on the env's namespace (e.g. a new `tidepool.io/expires-at`). */
    fun annotate(namespace: String, annotations: Map<String, String>)
}

/** Starts a service's build workflow for a tag (`--build`). */
fun interface BuildDispatcher {
    fun dispatch(repo: String, workflow: String, tag: String)
}
