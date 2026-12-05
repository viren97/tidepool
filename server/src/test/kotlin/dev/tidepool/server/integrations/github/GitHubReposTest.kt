package dev.tidepool.server.integrations.github

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.kohsuke.github.GitHubBuilder
import java.util.Base64

class GitHubReposTest {

    private val tideYaml = """
        service: orders-api
        image: 123456789012.dkr.ecr.ap-south-1.amazonaws.com/orders-api
        github: { repo: acme/orders-api }
        port: 8080
    """.trimIndent()

    private fun api() = FakeGitHubApi()
        .on("GET", "/repos/acme/orders-api", """{"id":1,"name":"orders-api","full_name":"acme/orders-api","owner":{"login":"acme","id":2},"url":"{base}/repos/acme/orders-api"}""")
        .on("GET", "/repos/acme/orders-api/pulls/42", """{"id":420,"number":42,"url":"{base}/repos/acme/orders-api/pulls/42",
            "head":{"ref":"feature/cart","sha":"ab12cd3ef"},"base":{"ref":"main","sha":"0000"}}""")
        .on("GET", "/repos/acme/orders-api/branches", """[{"name":"main","commit":{"sha":"9f8e7d6aa"}},{"name":"feature/Cart_v2","commit":{"sha":"77aa001bb"}}]""")
        .on("GET", "/repos/acme/orders-api/actions/workflows/build.yml", """{"id":99,"name":"build","path":".github/workflows/build.yml","url":"{base}/repos/acme/orders-api/actions/workflows/99"}""")
        .on("POST", "/repos/acme/orders-api/actions/workflows/99/dispatches", "", status = 204)
        .on("GET", "/repos/acme/orders-api/contents/tide.yaml", """{"type":"file","name":"tide.yaml","path":"tide.yaml","encoding":"base64",
            "content":"${Base64.getEncoder().encodeToString(tideYaml.toByteArray())}"}""")

    private fun repos(api: FakeGitHubApi) = GitHubRepos(GitHubBuilder().withEndpoint(api.url).build())

    @Test
    fun `resolves each tag convention`() = api().use { api ->
        val gh = repos(api)
        assertEquals(TagRef.PullRequest(42, "feature/cart", "ab12cd3ef"), gh.resolveTag("acme/orders-api", "pr-42"))
        assertEquals(TagRef.Branch("main", "9f8e7d6aa"), gh.resolveTag("acme/orders-api", "main"))
        assertEquals(TagRef.Branch("feature/Cart_v2", "77aa001bb"), gh.resolveTag("acme/orders-api", "feature-cart-v2"))
        assertEquals(TagRef.Commit("ab12cd3"), gh.resolveTag("acme/orders-api", "sha-ab12cd3"))
        assertEquals(TagRef.Release("1.4.0"), gh.resolveTag("acme/orders-api", "1.4.0"))
        assertEquals("No branch in acme/orders-api matches tag nope",
            assertThrows<GitHubLookupException> { gh.resolveTag("acme/orders-api", "nope") }.message)
        assertEquals("No pull request 99 in acme/orders-api",
            assertThrows<GitHubLookupException> { gh.resolveTag("acme/orders-api", "pr-99") }.message)
    }

    @Test
    fun `dispatches the build on the PR head branch`() = api().use { api ->
        repos(api).dispatchBuild("acme/orders-api", "build.yml", "pr-42")
        assertTrue("POST /repos/acme/orders-api/actions/workflows/99/dispatches" in api.requests)
        assertTrue(api.bodies.any { it.contains("\"ref\":\"feature/cart\"") && it.contains("\"tag\":\"pr-42\"") }, api.bodies.toString())
    }

    @Test
    fun `a commit tag can't be built`() = api().use { api ->
        val e = assertThrows<GitHubLookupException> { repos(api).dispatchBuild("acme/orders-api", "build.yml", "sha-ab12cd3") }
        assertEquals("sha-ab12cd3 is a commit, not a branch: it can't be built with --build", e.message)
    }

    @Test
    fun `reads tide yaml at the tag's commit`() = api().use { api ->
        val source = GitHubTideFileSource(mapOf("orders-api" to "acme/orders-api"), repos(api))
        val tide = source.load("orders-api", "pr-42")!!
        assertEquals("orders-api", tide.service)
        assertTrue(api.requests.any { it == "GET /repos/acme/orders-api/contents/tide.yaml?ref=ab12cd3ef" }, api.requests.toString())
        assertNull(source.load("unknown", "main"))
    }

    @Test
    fun `missing tide yaml is null`() = FakeGitHubApi()
        .on("GET", "/repos/acme/web", """{"id":3,"name":"web","full_name":"acme/web","owner":{"login":"acme","id":2},"url":"{base}/repos/acme/web"}""")
        .use { api -> assertNull(repos(api).tideYaml("acme/web", "main")) }

    @Test
    fun `slug matches the reusable workflow's tags`() {
        val gh = GitHubRepos(GitHubBuilder().withEndpoint("http://127.0.0.1:1").build())
        assertEquals("feature-cart", gh.slug("feature/cart"))
        assertEquals("main", gh.slug("main"))
    }
}
