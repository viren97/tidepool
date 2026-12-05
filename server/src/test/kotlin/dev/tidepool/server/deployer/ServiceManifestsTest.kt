package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.InfraMerger
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.template.ValueTemplates
import dev.tidepool.core.tide.TideYaml
import io.fabric8.kubernetes.api.model.Quantity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServiceManifestsTest {

    private fun fixture(name: String, tag: String = "main") = ResolvedService(
        name, tag, TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")).readText()), requested = true,
    )

    private val orders = fixture("orders-api", "pr-42")
    private val payments = fixture("payments-api")
    private val web = fixture("web")
    private val all = listOf(payments, orders, web)
    private val infra = InfraMerger.merge(all)

    private fun rendered(svc: ResolvedService): Map<String, String> {
        val r = ValueTemplates.renderEnv(svc.tide.env, ServiceManifests.templateContext(svc, all, infra, "orders-pr-42", "tide.acme.dev"))
        assertTrue(r.ok, r.violations.toString())
        return r.values
    }

    @Test
    fun `template context reflects the env`() {
        val ctx = ServiceManifests.templateContext(orders, all, infra, "orders-pr-42", "tide.acme.dev")
        assertEquals("orders", ctx.postgresDatabase)
        assertTrue(ctx.kafka && ctx.redis)
        assertEquals(setOf("payments-api", "orders-api", "web"), ctx.services.keys)
        assertNull(ServiceManifests.templateContext(web, all, infra, "orders-pr-42", "tide.acme.dev").postgresDatabase)
    }

    @Test
    fun `deployment pins the image by digest and renders env`() {
        val dep = ServiceManifests.deployment("orders-pr-42", orders, "sha256:abc", rendered(orders))
        assertEquals("orders-api", dep.metadata.name)
        assertEquals("pr-42", dep.metadata.annotations["tidepool.io/tag"])
        val c = dep.spec.template.spec.containers.single()
        assertEquals("<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api@sha256:abc", c.image)
        val env = c.env.associate { it.name to (it.value ?: "secret:${it.valueFrom.secretKeyRef.key}") }
        assertEquals(
            mapOf(
                "DATABASE_URL" to "postgresql://postgres.orders-pr-42.svc:5432/orders",
                "KAFKA_BROKERS" to "kafka.orders-pr-42.svc:9092",
                "REDIS_URL" to "redis://redis.orders-pr-42.svc:6379",
                "PAYMENTS_URL" to "http://payments-api.orders-pr-42.svc:8080",
                "PGUSER" to "secret:POSTGRES_USER",
                "PGPASSWORD" to "secret:POSTGRES_PASSWORD",
            ),
            env,
        )
    }

    @Test
    fun `probes and resources come from tide yaml`() {
        val c = ServiceManifests.deployment("orders-pr-42", orders, "sha256:abc", rendered(orders)).spec.template.spec.containers.single()
        assertEquals("/healthz", c.readinessProbe.httpGet.path)
        assertEquals(8080, c.readinessProbe.httpGet.port.intVal)
        assertEquals("/healthz", c.livenessProbe.httpGet.path)
        assertEquals(mapOf("cpu" to Quantity("250m"), "memory" to Quantity("512Mi")), c.resources.requests)
        assertEquals(c.resources.requests, c.resources.limits)
        assertEquals(8080, c.ports.single().containerPort)
    }

    @Test
    fun `services without postgres get no credentials`() {
        val c = ServiceManifests.deployment("orders-pr-42", web, "sha256:1", rendered(web)).spec.template.spec.containers.single()
        assertEquals(listOf("API_URL" to "https://orders-api-orders-pr-42.tide.acme.dev"), c.env.map { it.name to it.value })
    }

    @Test
    fun `service object only when there is a port`() {
        val svc = ServiceManifests.service("orders-pr-42", payments)!!
        assertEquals("payments-api", svc.metadata.name)
        assertEquals(8080, svc.spec.ports.single().port)
        val worker = payments.copy(name = "worker", tide = payments.tide.copy(service = "worker", port = null, health = null))
        assertNull(ServiceManifests.service("ns-1", worker))
        val dep = ServiceManifests.deployment("ns-1", worker, "sha256:2", emptyMap())
        val c = dep.spec.template.spec.containers.single()
        assertTrue(c.ports.isNullOrEmpty())
        assertNull(c.readinessProbe)
        assertEquals(listOf("Deployment"), ServiceManifests.all("ns-1", worker, "sha256:2", emptyMap()).map { it.kind })
    }
}
