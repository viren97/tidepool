package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.tide.TideYaml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RouteManifestsTest {

    private fun fixture(name: String) = ResolvedService(
        name, "main", TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")).readText()), requested = true,
    )

    @Test
    fun `exposed service gets a one-label host on the base domain`() {
        val ing = RouteManifests.route("orders-pr-42", fixture("orders-api"), "tide.acme.dev")!!
        assertEquals("orders-api", ing.metadata.name)
        assertEquals("orders-pr-42", ing.metadata.namespace)
        assertEquals("traefik", ing.spec.ingressClassName)
        val rule = ing.spec.rules.single()
        assertEquals("orders-api-orders-pr-42.tide.acme.dev", rule.host)
        val path = rule.http.paths.single()
        assertEquals("/", path.path)
        assertEquals("Prefix", path.pathType)
        assertEquals("orders-api", path.backend.service.name)
        assertEquals(8080, path.backend.service.port.number)
        assertEquals("https://orders-api-orders-pr-42.tide.acme.dev", RouteManifests.url("orders-api", "orders-pr-42", "tide.acme.dev"))
        assertEquals("http://web-demo.tide.localhost", RouteManifests.url("web", "demo", "tide.localhost", scheme = "http"))
    }

    @Test
    fun `web on port 80`() {
        assertEquals(80, RouteManifests.route("smoke-1", fixture("web"), "tide.acme.dev")!!.spec.rules.single().http.paths.single().backend.service.port.number)
    }

    @Test
    fun `services that are not exposed get no route`() {
        assertNull(RouteManifests.route("orders-pr-42", fixture("payments-api"), "tide.acme.dev"))
        val portless = fixture("web").let { it.copy(tide = it.tide.copy(port = null)) }
        assertNull(RouteManifests.route("orders-pr-42", portless, "tide.acme.dev"))
    }

    @Test
    fun `ingress class is configurable`() {
        assertEquals("traefik-int", RouteManifests.route("ns-1", fixture("web"), "d.dev", ingressClass = "traefik-int")!!.spec.ingressClassName)
    }

    @Test
    fun `too long a label is refused`() {
        val long = fixture("web").let { it.copy(name = "a".repeat(40)) }
        assertThrows<IllegalArgumentException> { RouteManifests.route("b".repeat(30), long, "tide.acme.dev") }
    }
}
