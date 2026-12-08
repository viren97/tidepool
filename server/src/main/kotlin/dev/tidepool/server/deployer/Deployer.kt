package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.InfraPlan
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.template.ValueTemplates
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.batch.v1.Job
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.KubernetesClientTimeoutException
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Deployer settings (from config later). */
data class DeployerSettings(
    val baseDomain: String,
    val quota: EnvQuota = EnvQuota(),
    val postgres: PostgresSettings = PostgresSettings(),
    val traefikNamespace: String = NetworkPolicyManifests.DEFAULT_TRAEFIK_NAMESPACE,
    val readyTimeout: Duration = Duration.ofMinutes(5),
    val urlScheme: String = "https",
)

/** Everything needed to deploy one env. [digests] maps service name to the `sha256:…` of its tag. */
data class DeployRequest(
    val meta: EnvMeta,
    val services: List<ResolvedService>,
    val infra: InfraPlan,
    val digests: Map<String, String>,
    val postgresPassword: String,
)

/** Progress of a deploy, one event per step as it starts and finishes (MVP.md §7 thread message). */
data class DeployProgress(val step: String, val state: State, val detail: String? = null) {
    enum class State { STARTED, DONE }
}

/** A deploy that stopped. [step] names where, [message] is ready to show to the user. */
class DeployException(val step: String, message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Waits until an applied object is ready. Swappable so tests don't need running controllers. */
fun interface ReadinessWaiter {
    fun await(client: KubernetesClient, obj: HasMetadata, timeout: Duration)
}

/** Writes one object to the cluster. Swappable because fabric8's mock server has no server-side apply. */
fun interface ObjectApplier {
    fun apply(client: KubernetesClient, obj: HasMetadata)
}

/** Server-side apply, taking ownership of every field Tidepool sets (MVP.md §2). Creates the object if missing. */
object ServerSideApply : ObjectApplier {
    override fun apply(client: KubernetesClient, obj: HasMetadata) {
        client.resource(obj).fieldManager("tidepool").forceConflicts().serverSideApply()
    }
}

/** Uses fabric8's readiness rules (Deployments, StatefulSets, …) and Job completion. */
object Fabric8Readiness : ReadinessWaiter {
    override fun await(client: KubernetesClient, obj: HasMetadata, timeout: Duration) {
        if (obj is Job) {
            client.resource(obj).waitUntilCondition({ job ->
                val status = job?.status ?: return@waitUntilCondition false
                if ((status.failed ?: 0) > (job.spec.backoffLimit ?: 6)) {
                    throw DeployException(obj.metadata.name, "Job ${obj.metadata.name} failed")
                }
                (status.succeeded ?: 0) >= 1
            }, timeout.toMillis(), TimeUnit.MILLISECONDS)
        } else {
            client.resource(obj).waitUntilReady(timeout.toMillis(), TimeUnit.MILLISECONDS)
        }
    }
}

/**
 * Applies an env to its namespace with server-side apply, in order (backlog C9):
 * namespace + quota + isolation → dependencies (wait ready) → per service, in dependency order:
 * migrate/seed Job (wait done), Deployment + Service (wait ready) → routes.
 * Deleting the namespace removes everything, so there's no per-object cleanup.
 */
class Deployer(
    private val client: KubernetesClient,
    private val settings: DeployerSettings,
    private val readiness: ReadinessWaiter = Fabric8Readiness,
    private val applier: ObjectApplier = ServerSideApply,
) {
    fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit = {}) {
        val ns = request.meta.namespace
        step("namespace", progress) {
            checkNamespaceIsOurs(ns)
            apply(NamespaceManifests.namespace(request.meta))
            apply(NamespaceManifests.resourceQuota(ns, settings.quota))
            apply(NamespaceManifests.limitRange(ns, settings.quota))
            apply(NetworkPolicyManifests.isolation(ns, settings.traefikNamespace))
        }
        dependencies(ns, request).forEach { (name, objects) ->
            step(name, progress) { objects.forEach(::apply); objects.filter(::hasReadiness).forEach(::await) }
        }
        val digestOf = { svc: ResolvedService ->
            request.digests[svc.name] ?: throw DeployException(svc.name, "No image digest for ${svc.name}:${svc.tag}")
        }
        for (svc in request.services) {
            val env = render(svc, request)
            val db = request.infra.postgres?.databases?.firstOrNull { it.service == svc.name }
            db?.let { MigrateJobManifests.job(ns, svc, it, digestOf(svc), env, settings.postgres.image) }?.let { job ->
                step("${svc.name}: migrate", progress) { replaceJob(job); await(job) }
            }
            step(svc.name, progress, detail = "${svc.tag}@${digestOf(svc)}") {
                ServiceManifests.all(ns, svc, digestOf(svc), env).forEach(::apply)
                ServiceManifests.deployment(ns, svc, digestOf(svc), env).let(::await)
            }
        }
        val routes = request.services.mapNotNull { RouteManifests.route(ns, it, settings.baseDomain) }
        if (routes.isNotEmpty()) step("routes", progress) { routes.forEach(::apply) }
    }

    private fun dependencies(ns: String, request: DeployRequest): List<Pair<String, List<HasMetadata>>> = buildList {
        request.infra.postgres?.let { add("postgres" to PostgresManifests.all(ns, it, request.postgresPassword, settings.postgres)) }
        request.infra.kafka?.let { add("kafka" to KafkaManifests.all(ns, it)) }
        if (request.infra.redis) add("redis" to RedisManifests.all(ns))
    }

    /** MVP.md §3.1: never reuse or touch a namespace Tidepool didn't create. */
    private fun checkNamespaceIsOurs(ns: String) {
        val existing = client.namespaces().withName(ns).get() ?: return
        if (existing.metadata.labels?.get(TideLabels.MANAGED_BY) != TideLabels.MANAGED_BY_VALUE) {
            throw DeployException("namespace", "Namespace $ns already exists and wasn't created by Tidepool")
        }
    }

    private fun render(svc: ResolvedService, request: DeployRequest): Map<String, String> {
        val ctx = ServiceManifests.templateContext(svc, request.services, request.infra, request.meta.namespace, settings.baseDomain, settings.urlScheme)
        val rendered = ValueTemplates.renderEnv(svc.tide.env, ctx)
        if (!rendered.ok) throw DeployException(svc.name, "tide.yaml of ${svc.name}: " + rendered.violations.joinToString("; "))
        return rendered.values
    }

    private fun hasReadiness(obj: HasMetadata) = obj.kind in setOf("StatefulSet", "Deployment")

    private fun apply(obj: HasMetadata) = applier.apply(client, obj)

    /** A Job's pod template can't change, and a finished Job doesn't run again: delete the old one first. */
    private fun replaceJob(job: Job) {
        client.resource(job).withPropagationPolicy(io.fabric8.kubernetes.api.model.DeletionPropagation.BACKGROUND)
            .withTimeout(1, TimeUnit.MINUTES).delete()
        apply(job)
    }

    private fun await(obj: HasMetadata) {
        try {
            readiness.await(client, obj, settings.readyTimeout)
        } catch (e: KubernetesClientTimeoutException) {
            throw DeployException(obj.metadata.name, "${obj.kind} ${obj.metadata.name} not ready after ${settings.readyTimeout.toMinutes()} min", e)
        }
    }

    private fun step(name: String, progress: (DeployProgress) -> Unit, detail: String? = null, block: () -> Unit) {
        progress(DeployProgress(name, DeployProgress.State.STARTED, detail))
        try {
            block()
        } catch (e: DeployException) {
            throw e
        } catch (e: Exception) {
            throw DeployException(name, "$name failed: ${e.message}", e)
        }
        progress(DeployProgress(name, DeployProgress.State.DONE, detail))
    }
}
