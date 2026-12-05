package dev.tidepool.core.resolve

import dev.tidepool.core.tide.GitHubSource
import dev.tidepool.core.tide.Requirements
import dev.tidepool.core.tide.TideFile
import dev.tidepool.core.tide.TideYaml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ServiceResolverTest {

    private fun tide(name: String, vararg requires: String, defaultTag: String = "main") = TideFile(
        service = name,
        image = "123.dkr.ecr.ap-south-1.amazonaws.com/$name",
        github = GitHubSource(repo = "acme/$name"),
        defaultTag = defaultTag,
        requires = Requirements(services = requires.toList()),
    )

    /** Same file at every tag; records each (service, tag) loaded. */
    private class MapSource(private val files: Map<String, TideFile>) : TideFileSource {
        val loads = mutableListOf<Pair<String, String?>>()
        override fun load(service: String, tag: String?): TideFile? {
            loads += service to tag
            return files[service]
        }
    }

    private fun resolver(vararg files: TideFile) = ServiceResolver(MapSource(files.associateBy { it.service }))

    private fun ResolvedServiceList.summary() = map { "${it.name}:${it.tag}${if (it.requested) "" else "*"}" }

    @Test
    fun `expands the three example services in dependency order`() {
        val fixtures = listOf("web", "orders-api", "payments-api").associateWith { name ->
            TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")).readText())
        }
        val result = ServiceResolver(MapSource(fixtures)).resolve(
            listOf(RequestedService("orders-api", "pr-42"), RequestedService("web")),
        )
        assertEquals(listOf("payments-api:main*", "orders-api:pr-42", "web:main"), result.summary())
    }

    @Test
    fun `pulls in required services recursively at their default tag`() {
        val result = resolver(
            tide("a", "b"),
            tide("b", "c"),
            tide("c", defaultTag = "stable"),
        ).resolve(listOf(RequestedService("a", "pr-1")))
        assertEquals(listOf("c:stable*", "b:main*", "a:pr-1"), result.summary())
    }

    @Test
    fun `a blank defaultTag falls back to main`() {
        val result = resolver(tide("a", defaultTag = "")).resolve(listOf(RequestedService("a")))
        assertEquals(listOf("a:main"), result.summary())
    }

    @Test
    fun `a tag the user gives wins over the default for a required service`() {
        val result = resolver(tide("a", "b"), tide("b")).resolve(
            listOf(RequestedService("a"), RequestedService("b", "pr-7")),
        )
        assertEquals(listOf("b:pr-7", "a:main"), result.summary())
    }

    @Test
    fun `a shared dependency appears once`() {
        val result = resolver(tide("a", "c"), tide("b", "c"), tide("c")).resolve(
            listOf(RequestedService("a"), RequestedService("b")),
        )
        assertEquals(listOf("c:main*", "a:main", "b:main"), result.summary())
    }

    @Test
    fun `the same service named twice with one tag is fine`() {
        val result = resolver(tide("a")).resolve(listOf(RequestedService("a", "x"), RequestedService("a", "x")))
        assertEquals(listOf("a:x"), result.summary())
    }

    @Test
    fun `reads tide yaml at the tag the service will run`() {
        val source = MapSource(mapOf("a" to tide("a", "b"), "b" to tide("b")))
        ServiceResolver(source).resolve(listOf(RequestedService("a", "pr-3")))
        // a has a tag: read once at that tag. b has none: read at head for its defaultTag, then at it.
        assertEquals(listOf("a" to "pr-3", "b" to null, "b" to "main"), source.loads)
    }

    @Test
    fun `detects a cycle and names the loop`() {
        val e = assertThrows<ResolveException> {
            resolver(tide("a", "b"), tide("b", "c"), tide("c", "b")).resolve(listOf(RequestedService("a")))
        }
        assertEquals(ResolveProblem.Cycle(listOf("b", "c", "b")), e.problem)
        assertEquals("Services require each other in a loop: b -> c -> b", e.message)
    }

    @Test
    fun `detects a service requiring itself`() {
        val e = assertThrows<ResolveException> { resolver(tide("a", "a")).resolve(listOf(RequestedService("a"))) }
        assertEquals(ResolveProblem.Cycle(listOf("a", "a")), e.problem)
    }

    @Test
    fun `unknown requested service`() {
        val e = assertThrows<ResolveException> { resolver(tide("a")).resolve(listOf(RequestedService("nope"))) }
        assertEquals("Unknown service \"nope\". See /tide services", e.message)
    }

    @Test
    fun `unknown required service names who requires it`() {
        val e = assertThrows<ResolveException> { resolver(tide("a", "ghost")).resolve(listOf(RequestedService("a"))) }
        assertEquals(ResolveProblem.UnknownService("ghost", requiredBy = "a"), e.problem)
        assertEquals("Unknown service \"ghost\" (required by a). See /tide services", e.message)
    }

    @Test
    fun `conflicting tags for one service`() {
        val e = assertThrows<ResolveException> {
            resolver(tide("a")).resolve(listOf(RequestedService("a", "x"), RequestedService("a", "y")))
        }
        assertEquals(ResolveProblem.ConflictingTags("a", listOf("x", "y")), e.problem)
    }

    @Test
    fun `tide yaml declaring another service name is refused`() {
        val source = TideFileSource { name, _ -> if (name == "a") tide("b") else null }
        val e = assertThrows<ResolveException> { ServiceResolver(source).resolve(listOf(RequestedService("a", "v1"))) }
        assertEquals("tide.yaml of a at v1 declares service \"b\"", e.message)
    }
}

private typealias ResolvedServiceList = List<ResolvedService>
