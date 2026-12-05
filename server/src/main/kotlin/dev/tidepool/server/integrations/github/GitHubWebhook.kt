package dev.tidepool.server.integrations.github

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** `tidepool.github.*` config. The webhook secret comes from the `tidepool/github` secret (MVP.md §6.3). */
@ConfigurationProperties("tidepool.github")
data class GitHubProperties(val webhookSecret: String = "") {
    override fun toString() = "GitHubProperties(webhookSecret=***)"
}

/** A build changed on GitHub. Listeners re-read the run's progress (the 15 s poll is the fallback, MVP.md §2). */
data class GitHubBuildEvent(
    /** `workflow_run` or `workflow_job`. */
    val event: String,
    /** `requested`, `in_progress`, `completed`, … */
    val action: String,
    val repo: String,
    val runId: Long,
    val status: String?,
    val conclusion: String?,
)

/** `X-Hub-Signature-256` check: HMAC-SHA256 of the raw body with the webhook secret, compared in constant time. */
object WebhookSignature {
    fun sign(secret: String, body: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        return "sha256=" + mac.doFinal(body).joinToString("") { "%02x".format(it) }
    }

    fun valid(secret: String, body: ByteArray, header: String?): Boolean =
        secret.isNotEmpty() && header != null && MessageDigest.isEqual(sign(secret, body).toByteArray(), header.toByteArray())
}

/**
 * `POST /api/github/webhook` (MVP.md §4.4, backlog D5). Accepts only signed deliveries; turns
 * `workflow_run` and `workflow_job` into [GitHubBuildEvent]s and acknowledges everything else.
 */
@RestController
class GitHubWebhookController(
    private val properties: GitHubProperties,
    private val events: ApplicationEventPublisher,
) {
    private val json = JsonMapper.builder().build()

    @PostMapping("/api/github/webhook")
    fun receive(
        @RequestHeader("X-GitHub-Event", required = false) event: String?,
        @RequestHeader("X-Hub-Signature-256", required = false) signature: String?,
        @RequestBody(required = false) body: ByteArray?,
    ): ResponseEntity<String> {
        val payload = body ?: ByteArray(0)
        if (!WebhookSignature.valid(properties.webhookSecret, payload, signature)) {
            return ResponseEntity.status(401).body("invalid signature")
        }
        val tree = try {
            json.readTree(payload)
        } catch (e: Exception) {
            return ResponseEntity.badRequest().body("body is not JSON")
        }
        val build = when (event) {
            "workflow_run" -> parse(event, tree, tree.path("workflow_run"), runId = tree.path("workflow_run").path("id"))
            "workflow_job" -> parse(event, tree, tree.path("workflow_job"), runId = tree.path("workflow_job").path("run_id"))
            else -> null
        }
        build?.let(events::publishEvent)
        return if (build != null) ResponseEntity.accepted().body("accepted") else ResponseEntity.ok("ignored")
    }

    private fun parse(event: String, root: JsonNode, item: JsonNode, runId: JsonNode): GitHubBuildEvent? {
        if (!runId.isNumber) return null
        return GitHubBuildEvent(
            event = event,
            action = root.path("action").asString(""),
            repo = root.path("repository").path("full_name").asString(""),
            runId = runId.asLong(),
            status = item.path("status").takeIf { it.isString }?.asString(),
            conclusion = item.path("conclusion").takeIf { it.isString }?.asString(),
        )
    }
}
