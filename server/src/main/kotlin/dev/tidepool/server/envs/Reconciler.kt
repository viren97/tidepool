package dev.tidepool.server.envs

import dev.tidepool.server.deployer.TideLabels
import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import io.fabric8.kubernetes.client.KubernetesClient
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Instant

/** The namespaces in the cluster that Tidepool created (labelled `managed-by=tidepool`). */
fun interface ManagedNamespaces {
    fun list(): Set<String>
}

class Fabric8ManagedNamespaces(private val client: KubernetesClient) : ManagedNamespaces {
    override fun list() = client.namespaces().withLabel(TideLabels.MANAGED_BY, TideLabels.MANAGED_BY_VALUE).list().items
        .filter { it.metadata.deletionTimestamp == null }.map { it.metadata.name }.toSet()
}

/**
 * What the last reconcile found. [orphans]: Tidepool namespaces with no env that should have one (left by a
 * crash, or a DB restore); they're reported, never deleted automatically. [missing]: envs that should be
 * running but whose namespace is gone (deleted by hand); they're marked FAILED.
 */
data class ReconcileReport(val at: Instant, val orphans: List<String>, val missing: List<String>)

/** Cluster vs DB check (backlog E11), every 10 minutes and on `GET /api/v1/admin/reconcile`. */
class Reconciler(
    private val namespaces: ManagedNamespaces,
    private val envs: () -> List<EnvRecord>,
    private val state: EnvState,
    private val jobs: JobProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    var last: ReconcileReport? = null
        private set

    @Scheduled(fixedDelayString = "\${tidepool.reconcile.interval:10m}", initialDelayString = "\${tidepool.reconcile.interval:10m}")
    fun tick() {
        if (!jobs.enabled) return
        try {
            reconcile()
        } catch (e: Exception) {
            log.warn("Reconcile failed", e)
        }
    }

    fun reconcile(): ReconcileReport {
        val inCluster = namespaces.list()
        val byName = envs().associateBy { it.namespace }
        val orphans = inCluster.filter { ns -> byName[ns]?.status?.let { it in EXPECTS_NAMESPACE || it in TRANSIENT } != true }.sorted()
        val missing = byName.values.filter { it.status in EXPECTS_NAMESPACE && it.namespace !in inCluster }.map { it.namespace }.sorted()

        orphans.forEach { log.warn("Orphan namespace {}: labelled managed-by=tidepool but no env needs it. Check it, then delete it by hand", it) }
        missing.forEach { ns ->
            state.setStatus(ns, EnvStatus.FAILED, "namespace missing")
            state.event(ns, "failed", "$ns failed: its namespace is gone from the cluster (deleted outside Tidepool). Refresh it or run down")
        }
        return ReconcileReport(clock.instant(), orphans, missing).also { last = it }
    }

    private companion object {
        /** States in which the namespace must exist. */
        val EXPECTS_NAMESPACE = setOf(EnvStatus.READY, EnvStatus.UPDATING)
        /** States in which it may or may not exist yet (being created, changed or deleted). */
        val TRANSIENT = setOf(EnvStatus.PENDING, EnvStatus.RESOLVING, EnvStatus.WAITING_FOR_BUILD, EnvStatus.PROVISIONING,
            EnvStatus.DEPLOYING, EnvStatus.FAILED, EnvStatus.DELETING)
    }
}
