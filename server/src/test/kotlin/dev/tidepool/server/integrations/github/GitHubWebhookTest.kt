package dev.tidepool.server.integrations.github

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Tag
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.context.event.EventListener
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["tidepool.github.webhook-secret=test-secret"])
@Import(GitHubWebhookTest.Capture::class, PostgresTestConfig::class)
@Tag("integration")
class GitHubWebhookTest(@Value("\${local.server.port}") private val port: Int) {

    @TestConfiguration
    class Capture {
        val events = mutableListOf<GitHubBuildEvent>()

        @EventListener
        fun on(e: GitHubBuildEvent) {
            events += e
        }
    }

    @Autowired
    lateinit var capture: Capture

    @BeforeEach
    fun clear() = capture.events.clear()

    private val http = HttpClient.newHttpClient()

    private fun post(event: String, body: String, signature: String? = WebhookSignature.sign("test-secret", body.toByteArray())): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI.create("http://localhost:$port/api/github/webhook"))
            .header("X-GitHub-Event", event)
            .header("Content-Type", "application/json")
            .apply { signature?.let { header("X-Hub-Signature-256", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `signed workflow_run becomes a build event`() {
        val body = """{"action":"completed","workflow_run":{"id":7,"status":"completed","conclusion":"failure"},"repository":{"full_name":"acme/orders-api"}}"""
        val res = post("workflow_run", body)
        assertEquals(202, res.statusCode())
        assertEquals(listOf(GitHubBuildEvent("workflow_run", "completed", "acme/orders-api", 7, "completed", "failure")), capture.events)
    }

    @Test
    fun `signed workflow_job carries its run id`() {
        val body = """{"action":"in_progress","workflow_job":{"id":70,"run_id":7,"status":"in_progress","conclusion":null},"repository":{"full_name":"acme/orders-api"}}"""
        assertEquals(202, post("workflow_job", body).statusCode())
        assertEquals(GitHubBuildEvent("workflow_job", "in_progress", "acme/orders-api", 7, "in_progress", null), capture.events.single())
    }

    @Test
    fun `bad or missing signature is rejected`() {
        val body = """{"action":"completed","workflow_run":{"id":7}}"""
        assertEquals(401, post("workflow_run", body, signature = "sha256=00").statusCode())
        assertEquals(401, post("workflow_run", body, signature = null).statusCode())
        assertEquals(401, post("workflow_run", body, signature = WebhookSignature.sign("other", body.toByteArray())).statusCode())
        assertTrue(capture.events.isEmpty())
    }

    @Test
    fun `other events are acknowledged and ignored`() {
        assertEquals(200, post("ping", """{"zen":"Keep it logically awesome."}""").statusCode())
        assertTrue(capture.events.isEmpty())
    }

    @Test
    fun `signature helper`() {
        // Example from GitHub's webhook docs.
        assertEquals(
            "sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17",
            WebhookSignature.sign("It's a Secret to Everybody", "Hello, World!".toByteArray()),
        )
        assertFalse(WebhookSignature.valid("", "x".toByteArray(), "sha256=00")) // no secret configured: reject everything
    }
}
