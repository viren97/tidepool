package dev.tidepool.server.envs

import dev.tidepool.server.deployer.TideLabels
import dev.tidepool.server.jobs.JobHandler
import dev.tidepool.server.schedule.OffHoursScheduler
import dev.tidepool.server.schedule.SleepParams
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import tools.jackson.module.kotlin.readValue
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** EXTEND params: how much to add to the TTL. */
data class ExtendParams(val by: Duration, val actor: String? = null) {
    fun toJson(): String = json.writeValueAsString(this)
}

/** DELETE params: why (`TTL`, or `by @asha`). */
data class DeleteParams(val reason: String) {
    fun toJson(): String = json.writeValueAsString(this)
}

/**
 * EXTEND (MVP.md §8 `extend <ns> <dur>`, backlog E5): pushes `expires_at` out by the duration, from now
 * if it has already passed, capped at now + `maxTtl`, and updates the namespace annotation.
 */
class ExtendEnvHandler(
    private val state: EnvState,
    private val deployer: EnvDeployer,
    private val maxTtl: Duration,
    private val clock: Clock = Clock.systemUTC(),
) : JobHandler {
    override val kind = JobKind.EXTEND

    override fun steps(job: JobRecord) = listOf("extend")

    override fun run(job: JobRecord, step: String): String {
        val params: ExtendParams = json.readValue(job.params)
        val env = state.env(job.namespace)
        if (env.status == EnvStatus.DELETED || env.status == EnvStatus.DELETING) throw EnvJobException("${job.namespace} is deleted")
        val now = clock.instant()
        val wanted = maxOf(env.expiresAt, now) + params.by
        val cap = now + maxTtl
        val expires = minOf(wanted, cap)
        state.setExpiry(job.namespace, expires)
        if (env.status.inCluster()) deployer.annotate(job.namespace, mapOf(TideLabels.EXPIRES_AT to expires.toString()))
        val capped = if (wanted > cap) " (capped at ${maxTtl.toHours()}h)" else ""
        val text = "${job.namespace} now expires at $expires$capped"
        state.event(job.namespace, "extended", text)
        return text
    }
}

/** DELETE (MVP.md §8 `down`, TTL expiry; backlog E5): `DELETING` → namespace gone → `DELETED`. */
class DeleteEnvHandler(private val state: EnvState, private val deployer: EnvDeployer) : JobHandler {
    override val kind = JobKind.DELETE

    override fun steps(job: JobRecord) = listOf("delete")

    override fun run(job: JobRecord, step: String): String {
        val params: DeleteParams = json.readValue(job.params)
        val ns = job.namespace
        if (state.env(ns).status == EnvStatus.DELETED) return "already deleted"
        state.setStatus(ns, EnvStatus.DELETING)
        deployer.deleteNamespace(ns)
        state.markDeleted(ns)
        val text = "$ns deleted (${params.reason})"
        state.event(ns, "deleted", text)
        return text
    }

    override fun failed(job: JobRecord, reason: String) {
        state.setStatus(job.namespace, EnvStatus.FAILED, "delete failed: $reason")
        state.event(job.namespace, "failed", "${job.namespace} failed at DELETING: $reason")
    }
}

/**
 * SLEEP (MVP.md §3.5 off-hours destroy, backlog E9): deletes the namespace like `down`, but keeps the env and its
 * recipe, as `SLEEPING_DESTROYED`, so it can be recreated (by hand, or in the morning with `--recreate-morning`).
 */
class SleepEnvHandler(private val state: EnvState, private val deployer: EnvDeployer) : JobHandler {
    override val kind = JobKind.SLEEP

    override fun steps(job: JobRecord) = listOf("sleep")

    override fun run(job: JobRecord, step: String): String {
        val params: SleepParams = json.readValue(job.params)
        val ns = job.namespace
        if (!state.env(ns).status.inCluster()) return "already asleep or gone"
        deployer.deleteNamespace(ns)
        state.setStatus(ns, EnvStatus.SLEEPING_DESTROYED)
        val recreate = params.recreateAt?.let {
            ", auto-recreate ${OffHoursScheduler.time(it, ZoneId.of(params.zone))}"
        } ?: ""
        val text = "$ns destroyed for the night, recipe saved$recreate"
        state.event(ns, "destroyed", text)
        return text
    }
}

/** Whether the env has a namespace in the cluster right now. */
fun EnvStatus.inCluster() = this != EnvStatus.DELETED && this != EnvStatus.SLEEPING_DESTROYED && this != EnvStatus.PENDING

private fun maxOf(a: Instant, b: Instant) = if (a > b) a else b
private fun minOf(a: Instant, b: Instant) = if (a < b) a else b
