package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.InfraMerger
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.tide.TideYaml
import io.fabric8.kubernetes.api.model.HasMetadata
import io.fabric8.kubernetes.api.model.NamespaceBuilder
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.KubernetesClientTimeoutException
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

@EnableKubernetesMockClient(crud = true)
class DeployerTest {

    lateinit var client: KubernetesClient

    private fun fixture(name: String, tag: String = "main") = ResolvedService(
        name, tag, TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")).readText()), requested = true,
    )

    private val services = listOf(fixture("payments-api"), fixture("orders-api", "pr-42"), fixture("web"))
    private val request = DeployRequest(
        meta = EnvMeta("orders-pr-42", "asha", Instant.parse("2026-12-06T10:00:00Z"), emptyList(), "office-ist"),
        services = services,
        infra = InfraMerger.merge(services),
        digests = mapOf("payments-api" to "sha256:p", "orders-api" to "sha256:o", "web" to "sha256:w"),
        postgresPassword = "pw",
    )

    /** Records what was awaited instead of waiting for controllers the mock server doesn't run. */
    private val awaited = mutableListOf<String>()
    private val instantReady = ReadinessWaiter { _, obj: HasMetadata, _ -> awaited += "${obj.kind}/${obj.metadata.name}" }

    private fun deployer(readiness: ReadinessWaiter = instantReady) =
        Deployer(client, DeployerSettings(baseDomain = "tide.acme.dev"), readiness, createOrUpdate)

    /** The mock server can't do server-side apply; the k3s integration test covers it. */
    private val createOrUpdate = ObjectApplier { c, obj -> c.resource(obj).createOr { it.update() } }

    @Test
    fun `deploys everything into the namespace in order`() {
        val events = mutableListOf<String>()
        deployer().deploy(request) { events += "${it.step}:${it.state}" }

        assertEquals(
            listOf(
                "namespace", "postgres", "kafka", "redis",
                "payments-api: migrate", "payments-api", "orders-api: migrate", "orders-api", "web", "routes",
            ),
            events.filter { it.endsWith(":DONE") }.map { it.removeSuffix(":DONE") },
        )
        assertEquals(
            listOf(
                "StatefulSet/postgres", "StatefulSet/kafka", "Deployment/redis",
                "Job/payments-api-migrate", "Deployment/payments-api",
                "Job/orders-api-migrate", "Deployment/orders-api", "Deployment/web",
            ),
            awaited,
        )

        val ns = client.namespaces().withName("orders-pr-42").get()
        assertEquals("tidepool", ns.metadata.labels["app.kubernetes.io/managed-by"])
        val inNs = client.apps().deployments().inNamespace("orders-pr-42").list().items.map { it.metadata.name }.toSet()
        assertEquals(setOf("redis", "payments-api", "orders-api", "web"), inNs)
        assertNotNull(client.network().v1().networkPolicies().inNamespace("orders-pr-42").withName("tidepool-isolation").get())
        assertNotNull(client.resourceQuotas().inNamespace("orders-pr-42").withName("tidepool-quota").get())
        val hosts = client.network().v1().ingresses().inNamespace("orders-pr-42").list().items.map { it.spec.rules.single().host }.toSet()
        assertEquals(setOf("orders-api-orders-pr-42.tide.acme.dev", "web-orders-pr-42.tide.acme.dev"), hosts)
        val image = client.apps().deployments().inNamespace("orders-pr-42").withName("orders-api").get().spec.template.spec.containers.single().image
        assertTrue(image.endsWith("/orders-api@sha256:o"))
    }

    @Test
    fun `deploying again is idempotent`() {
        deployer().deploy(request)
        deployer().deploy(request)
        assertEquals(4, client.apps().deployments().inNamespace("orders-pr-42").list().items.size)
    }

    @Test
    fun `refuses a namespace Tidepool did not create`() {
        client.namespaces().resource(NamespaceBuilder().withNewMetadata().withName("orders-pr-42").endMetadata().build()).create()
        val e = assertThrows<DeployException> { deployer().deploy(request) }
        assertEquals("namespace", e.step)
        assertEquals("Namespace orders-pr-42 already exists and wasn't created by Tidepool", e.message)
    }

    @Test
    fun `readiness timeout names the step`() {
        val slowOrders = ReadinessWaiter { _, obj, _ ->
            if (obj.metadata.name == "orders-api") throw KubernetesClientTimeoutException(obj, 1, java.util.concurrent.TimeUnit.SECONDS)
        }
        val events = mutableListOf<String>()
        val e = assertThrows<DeployException> { deployer(slowOrders).deploy(request) { events += "${it.step}:${it.state}" } }
        assertEquals("orders-api", e.step)
        assertEquals("Deployment orders-api not ready after 5 min", e.message)
        assertEquals("orders-api:STARTED", events.last())
    }

    @Test
    fun `missing digest fails before deploying the service`() {
        val e = assertThrows<DeployException> { deployer().deploy(request.copy(digests = request.digests - "web")) }
        assertEquals("web", e.step)
        assertEquals("No image digest for web:main", e.message)
    }
}
