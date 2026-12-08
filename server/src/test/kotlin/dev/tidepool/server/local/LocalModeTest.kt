package dev.tidepool.server.local

import com.sun.net.httpserver.HttpServer
import dev.tidepool.server.integrations.aws.RegistryException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant

class LocalModeTest {

    @TempDir
    lateinit var dir: File

    private var server: HttpServer? = null

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `tide files come from folders with the image pointed at the local registry`() {
        File(dir, "web").mkdirs()
        File(dir, "web/tide.yaml").writeText("service: web\nimage: <acct>.dkr.ecr.ap-south-1.amazonaws.com/web\ngithub: { repo: acme/web, workflow: build.yml }\nport: 80\n")
        File(dir, "notes").mkdirs()
        val source = LocalTideFileSource(dir, "k3d-tidepool-registry:5001")

        assertEquals(listOf("web"), source.services())
        assertEquals("k3d-tidepool-registry:5001/web", source.load("web", "feature-x")!!.image)
        assertNull(source.load("payments-api", null))
    }

    @Test
    fun `registry v2 digests and tags, newest first by the image config's created time`() {
        val registry = RegistryV2ImageRegistry(fakeRegistry(), PREFIX)

        assertEquals("sha256:new", registry.digest("$PREFIX/web", "main"))
        assertNull(registry.digest("$PREFIX/web", "gone"))
        assertEquals(
            listOf("main" to Instant.parse("2026-12-08T10:00:00Z"), "old" to Instant.parse("2026-12-01T10:00:00Z")),
            registry.recentTags("$PREFIX/web", 5).map { it.tag to it.pushedAt },
        )
        assertEquals(emptyList<Any>(), registry.recentTags("$PREFIX/missing", 5))
    }

    @Test
    fun `an image outside the local registry is a readable error`() {
        val e = assertThrows<RegistryException> { RegistryV2ImageRegistry(fakeRegistry(), PREFIX).digest("<acct>.dkr.ecr/web", "main") }
        assertEquals("<acct>.dkr.ecr/web isn't in the local registry ($PREFIX/<name>)", e.message)
    }

    @Test
    fun `an unreachable registry says how to start it`() {
        val e = assertThrows<RegistryException> { RegistryV2ImageRegistry("http://127.0.0.1:1", PREFIX).digest("$PREFIX/web", "main") }
        assertEquals("Can't reach the local registry at http://127.0.0.1:1 for $PREFIX/web: is it running (scripts/local/up.sh)?", e.message)
    }

    /** `registry:2` for repository `web` with tags `main` (digest `new`) and `old`. */
    private fun fakeRegistry(): String {
        val digests = mapOf("main" to "sha256:new", "old" to "sha256:old", "sha256:new" to "sha256:new", "sha256:old" to "sha256:old")
        val created = mapOf("sha256:new" to "2026-12-08T10:00:00Z", "sha256:old" to "2026-12-01T10:00:00Z")
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v2/") { ex ->
            val path = ex.requestURI.path
            val (status, body) = when {
                path == "/v2/web/tags/list" -> 200 to """{"name":"web","tags":["old","main"]}"""
                path.startsWith("/v2/web/manifests/") -> digests[path.substringAfterLast('/')]?.let { d ->
                    ex.responseHeaders.add("Docker-Content-Digest", d)
                    200 to """{"config":{"digest":"cfg-$d"}}"""
                } ?: (404 to "{}")
                path.startsWith("/v2/web/blobs/cfg-") -> 200 to """{"created":"${created[path.substringAfter("cfg-")]}"}"""
                else -> 404 to "{}"
            }
            val bytes = body.toByteArray()
            if (ex.requestMethod == "HEAD") ex.sendResponseHeaders(status, -1) else ex.sendResponseHeaders(status, bytes.size.toLong())
            if (ex.requestMethod != "HEAD") ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}"
    }

    private companion object {
        const val PREFIX = "k3d-tidepool-registry:5001"
    }
}
