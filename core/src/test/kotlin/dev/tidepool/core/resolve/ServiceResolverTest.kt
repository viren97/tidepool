package dev.tidepool.core.resolve

import dev.tidepool.core.tide.GitHubSource
import dev.tidepool.core.tide.Requirements
import dev.tidepool.core.tide.TideFile
import dev.tidepool.core.tide.TideYaml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ServiceResolverTest {

    private fun tide(service: String, requires: List<String> = emptyList(), defaultTag: String = "main") = TideFile(
        service = service,
        image = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/$service",
        github = GitHubSource("acme/$service"),
        defaultTag = defaultTag,
        requires = Requirements(services = requires),
    )

    /** Same file at every tag; records each (service, tag) load. */
    private class MapSource(files: List<TideFile>) : TideFileSource {
        private val byName = files.associateBy { it.service }
        val loads = mutableListOf<Pair<String, String?>>()
        override fun load(service: String, tag: String?): TideFile? {
            loads += service to tag
            return byName[service]
        }
    }

    private fun resolver(vararg files: TideFile) = ServiceResolver(MapSource(files.toList()))

    private fun List<ResolvedService>.summary() = map { "${it.name}:${it.tag}${if (it.requested) "" else "*"}" }

    @Test
    fun `example services resolve dependencies first`() {
        val files = listOf("orders-api", "payments-api", "web").map {
            TideYaml.load(javaClass.getResource("/fixtures/tide/$it.yaml")!!.readText())
        }
        val result = ServiceResolver(MapSource(files)).resolve(listOf(RequestedService("orders-api", "pr-42")))
        assertEquals("orders-api", result.last().name)
        assertEquals("pr-42", result.last().tag)
        assertEquals(result.map { it.name }.toSet().size, result.size)
        result.dropLast(1).forEach { assertEquals(false, it.requested) }
    }

    @Test
    fun `untagged service uses its defaultTag`() {
        val result = resolver(tide("web", defaultTag = "develop")).resolve(listOf(RequestedService("web")))
        assertEquals(listOf("web:develop"), result.summary())
    }

    @Test
    fun `required services expand recursively at their defaultTag`() {
        val r = resolver(
            tide("web", requires = listOf("orders-api")),
            tide("orders-api", requires = listOf("payments-api")),
            tide("payments-api", defaultTag = "release"),
        )
        val result = r.resolve(listOf(RequestedService("web", "pr-7")))
        assertEquals(listOf("payments-api:release*", "orders-api:main*", "web:pr-7"), result.summary())
    }

    @Test
    fun `a tag given by the user wins over defaultTag for a required service`() {
        val r = resolver(tide("orders-api", requires = listOf("payments-api")), tide("payments-api"))
        val result = r.resolve(listOf(RequestedService("orders-api", "pr-42"), RequestedService("payments-api", "pr-9")))
        assertEquals(listOf("payments-api:pr-9", "orders-api:pr-42"), result.summary())
    }

    @Test
    fun `shared dependency appears once`() {
        val r = resolver(
            tide("web", requires = listOf("orders-api", "payments-api")),
            tide("orders-api", requires = listOf("payments-api")),
            tide("payments-api"),
        )
        assertEquals(listOf("payments-api:main*", "orders-api:main*", "web:main"), r.resolve(listOf(RequestedService("web"))).summary())
    }

    @Test
    fun `tide yaml is read at the resolved tag`() {
        val source = MapSource(listOf(tide("web", defaultTag = "develop")))
        ServiceResolver(source).resolve(listOf(RequestedService("web")))
        assertEquals(listOf("web" to null, "web" to "develop"), source.loads)
    }

    @Test
    fun `same service twice with the same tag is fine`() {
        val result = resolver(tide("web")).resolve(listOf(RequestedService("web", "pr-1"), RequestedService("web", "pr-1")))
        assertEquals(listOf("web:pr-1"), result.summary())
    }

    @Test
    fun `conflicting tags are refused`() {
        val e = assertThrows<ResolveException> {
            resolver(tide("web")).resolve(listOf(RequestedService("web", "pr-1"), RequestedService("web", "pr-2")))
        }
        assertEquals(ResolveProblem.ConflictingTags("web", listOf("pr-1", "pr-2")), e.problem)
    }

    @Test
    fun `cycle is reported with its path`() {
        val r = resolver(
            tide("web", requires = listOf("orders-api")),
            tide("orders-api", requires = listOf("payments-api")),
            tide("payments-api", requires = listOf("orders-api")),
        )
        val e = assertThrows<ResolveException> { r.resolve(listOf(RequestedService("web"))) }
        assertEquals(ResolveProblem.Cycle(listOf("orders-api", "payments-api", "orders-api")), e.problem)
        assertEquals("Services require each other in a loop: orders-api -> payments-api -> orders-api", e.message)
    }

    @Test
    fun `self requirement is a cycle`() {
        val e = assertThrows<ResolveException> { resolver(tide("web", requires = listOf("web"))).resolve(listOf(RequestedService("web"))) }
        assertEquals(ResolveProblem.Cycle(listOf("web", "web")), e.problem)
    }

    @Test
    fun `unknown required service names who needs it`() {
        val e = assertThrows<ResolveException> {
            resolver(tide("orders-api", requires = listOf("ledger"))).resolve(listOf(RequestedService("orders-api")))
        }
        assertEquals(ResolveProblem.UnknownService("ledger", "orders-api"), e.problem)
        assertEquals("Unknown service \"ledger\" (required by orders-api). See /tide services", e.message)
    }

    @Test
    fun `unknown requested service`() {
        val e = assertThrows<ResolveException> { resolver().resolve(listOf(RequestedService("nope", "main"))) }
        assertInstanceOf(ResolveProblem.UnknownService::class.java, e.problem)
    }

    @Test
    fun `tide yaml declaring another service is refused`() {
        val source = TideFileSource { _, _ -> tide("payments-api") }
        val e = assertThrows<ResolveException> { ServiceResolver(source).resolve(listOf(RequestedService("orders-api", "pr-1"))) }
        assertEquals(ResolveProblem.NameMismatch("orders-api", "pr-1", "payments-api"), e.problem)
    }
}
