package dev.tidepool.server.deployer

import io.fabric8.kubernetes.api.model.Quantity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.time.Instant

class NamespaceManifestsTest {

    private val meta = EnvMeta(
        namespace = "orders-pr-42",
        owner = "asha",
        expiresAt = Instant.parse("2026-11-28T10:00:00Z"),
        services = listOf(
            ServiceImage("orders-api", "pr-42", "sha256:aa"),
            ServiceImage("payments-api", "main", "sha256:bb"),
        ),
        schedule = "office-ist",
        recreateMorning = true,
        slackThread = "C0123/1732600000.000100",
    )

    @Test
    fun `namespace carries the labels and annotations from MVP 3_2`() {
        val ns = NamespaceManifests.namespace(meta)
        assertEquals("orders-pr-42", ns.metadata.name)
        assertEquals(mapOf("app.kubernetes.io/managed-by" to "tidepool", "tidepool.io/owner" to "asha"), ns.metadata.labels)
        assertEquals(
            mapOf(
                "tidepool.io/expires-at" to "2026-11-28T10:00:00Z",
                "tidepool.io/services" to "orders-api:pr-42@sha256:aa, payments-api:main@sha256:bb",
                "tidepool.io/schedule" to "office-ist",
                "tidepool.io/recreate-morning" to "true",
                "tidepool.io/slack-thread" to "C0123/1732600000.000100",
            ),
            ns.metadata.annotations,
        )
    }

    @Test
    fun `keep-until is set only when kept`() {
        assertFalse("tidepool.io/keep-until" in NamespaceManifests.namespace(meta).metadata.annotations)
        val kept = NamespaceManifests.namespace(meta.copy(keepUntil = Instant.parse("2026-11-28T03:30:00Z")))
        assertEquals("2026-11-28T03:30:00Z", kept.metadata.annotations["tidepool.io/keep-until"])
    }

    @Test
    fun `owner is made a valid label value`() {
        assertEquals("Asha-K", TideLabels.labelValue("Asha K"))
        assertEquals("a.b_c", TideLabels.labelValue("-a.b_c-"))
        assertEquals(63, TideLabels.labelValue("x".repeat(80)).length)
    }

    @Test
    fun `resource quota caps cpu, memory and volumes`() {
        val q = NamespaceManifests.resourceQuota("orders-pr-42", EnvQuota())
        assertEquals("orders-pr-42", q.metadata.namespace)
        assertEquals("tidepool", q.metadata.labels["app.kubernetes.io/managed-by"])
        assertEquals(
            mapOf(
                "requests.cpu" to Quantity("4"), "limits.cpu" to Quantity("4"),
                "requests.memory" to Quantity("8Gi"), "limits.memory" to Quantity("8Gi"),
                "persistentvolumeclaims" to Quantity("5"), "requests.storage" to Quantity("20Gi"),
            ),
            q.spec.hard,
        )
    }

    @Test
    fun `limit range gives containers default requests and limits`() {
        val limit = NamespaceManifests.limitRange("orders-pr-42", EnvQuota(defaultLimitCpu = "1")).spec.limits.single()
        assertEquals("Container", limit.type)
        assertEquals(mapOf("cpu" to Quantity("100m"), "memory" to Quantity("128Mi")), limit.defaultRequest)
        assertEquals(mapOf("cpu" to Quantity("1"), "memory" to Quantity("512Mi")), limit.default)
    }
}
