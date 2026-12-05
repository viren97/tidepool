package dev.tidepool.server.envs

import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import io.fabric8.kubernetes.api.model.NamespaceBuilder
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient
import java.time.Instant

@EnableKubernetesMockClient(crud = true)
class ReconcilerTest {
    lateinit var client: KubernetesClient

    private val envs = mutableMapOf<String, EnvRecord>()
    private val events = mutableListOf<String>()
    private val state = object : EnvState {
        override fun env(namespace: String) = envs.getValue(namespace)
        override fun setStatus(namespace: String, status: EnvStatus, detail: String?) {
            envs[namespace] = envs.getValue(namespace).copy(status = status, statusDetail = detail)
        }
        override fun event(namespace: String, type: String, message: String) { events += "$type: $message" }
        override fun saveRecipe(namespace: String, recipe: Recipe) {}
        override fun recipe(namespace: String): Recipe? = null
        override fun setExpiry(namespace: String, expiresAt: Instant) {}
        override fun markDeleted(namespace: String) {}
        override fun wokeUp(namespace: String, at: Instant) {}
    }

    private fun env(ns: String, status: EnvStatus) {
        envs[ns] = EnvRecord(namespace = ns, owner = "asha", schedule = "office-ist", status = status, expiresAt = Instant.EPOCH)
    }

    @Test
    fun `reports orphans and fails envs whose namespace is gone`() {
        env("ready-1", EnvStatus.READY)
        env("gone-1", EnvStatus.READY)
        env("starting-1", EnvStatus.PROVISIONING)
        env("asleep-1", EnvStatus.SLEEPING_DESTROYED)
        val cluster = setOf("ready-1", "starting-1", "asleep-1", "stray-1")

        val report = Reconciler({ cluster }, { envs.values.toList() }, state, JobProperties()).reconcile()

        assertEquals(listOf("asleep-1", "stray-1"), report.orphans)
        assertEquals(listOf("gone-1"), report.missing)
        assertEquals(EnvStatus.FAILED, envs.getValue("gone-1").status)
        assertEquals("namespace missing", envs.getValue("gone-1").statusDetail)
        assertEquals(listOf("failed: gone-1 failed: its namespace is gone from the cluster (deleted outside Tidepool). Refresh it or run down"), events)
        assertEquals(EnvStatus.PROVISIONING, envs.getValue("starting-1").status)
    }

    @Test
    fun `off with the job runner`() {
        val r = Reconciler({ error("not called") }, { emptyList() }, state, JobProperties(enabled = false))
        r.tick()
        assertEquals(null, r.last)
    }

    @Test
    fun `only namespaces labelled managed-by=tidepool count`() {
        client.namespaces().resource(NamespaceBuilder().withNewMetadata().withName("orders-pr-42")
            .addToLabels("app.kubernetes.io/managed-by", "tidepool").endMetadata().build()).create()
        client.namespaces().resource(NamespaceBuilder().withNewMetadata().withName("payments").endMetadata().build()).create()
        assertEquals(setOf("orders-pr-42"), Fabric8ManagedNamespaces(client).list())
    }
}
