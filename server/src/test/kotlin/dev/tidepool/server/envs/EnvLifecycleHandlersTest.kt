package dev.tidepool.server.envs

import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.TideLabels
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class EnvLifecycleHandlersTest {
    private val t0 = Instant.parse("2026-12-07T10:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)

    private class MemState(var env: EnvRecord) : EnvState {
        val events = mutableListOf<Pair<String, String>>()
        override fun env(namespace: String) = env
        override fun setStatus(namespace: String, status: EnvStatus, detail: String?) { env = env.copy(status = status, statusDetail = detail) }
        override fun event(namespace: String, type: String, message: String) { events += type to message }
        override fun saveRecipe(namespace: String, recipe: Recipe) {}
        override fun recipe(namespace: String): Recipe? = null
        override fun setExpiry(namespace: String, expiresAt: Instant) { env = env.copy(expiresAt = expiresAt) }
        override fun markDeleted(namespace: String) { env = env.copy(status = EnvStatus.DELETED, deletedAt = Instant.now()) }
        override fun wokeUp(namespace: String, at: Instant) {}
    }

    private class RecordingDeployer : EnvDeployer {
        val calls = mutableListOf<String>()
        var failDelete: Exception? = null
        override fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit) {}
        override fun postgresPassword(namespace: String) = "pw"
        override fun resetData(namespace: String) { calls += "reset $namespace" }
        override fun deleteNamespace(namespace: String) { failDelete?.let { throw it }; calls += "delete $namespace" }
        override fun annotate(namespace: String, annotations: Map<String, String>) { calls += "annotate $namespace $annotations" }
    }

    private val state = MemState(
        EnvRecord(namespace = "orders-pr-42", owner = "asha", schedule = "office-ist", status = EnvStatus.READY,
            expiresAt = t0 + Duration.ofHours(10), createdAt = t0),
    )
    private val deployer = RecordingDeployer()

    private fun extend(by: Duration) = ExtendEnvHandler(state, deployer, Duration.ofHours(168), clock).let { h ->
        val job = JobRecord(id = 1, namespace = "orders-pr-42", kind = JobKind.EXTEND, params = ExtendParams(by).toJson())
        h.steps(job).map { h.run(job, it) }.last()
    }

    private fun delete(reason: String) = DeleteEnvHandler(state, deployer).let { h ->
        val job = JobRecord(id = 2, namespace = "orders-pr-42", kind = JobKind.DELETE, params = DeleteParams(reason).toJson())
        h.steps(job).map { h.run(job, it) }.last()
    }

    @Test
    fun `extend adds to the current expiry and updates the annotation`() {
        val text = extend(Duration.ofDays(2))
        val expires = t0 + Duration.ofHours(58)
        assertEquals(expires, state.env.expiresAt)
        assertEquals("orders-pr-42 now expires at $expires", text)
        assertEquals(listOf("annotate orders-pr-42 ${mapOf(TideLabels.EXPIRES_AT to expires.toString())}"), deployer.calls)
        assertEquals("extended" to text, state.events.last())
    }

    @Test
    fun `extend counts from now once expired and is capped at the max TTL`() {
        state.env = state.env.copy(expiresAt = t0 - Duration.ofHours(1))
        extend(Duration.ofHours(2))
        assertEquals(t0 + Duration.ofHours(2), state.env.expiresAt)

        val text = extend(Duration.ofDays(30))
        assertEquals(t0 + Duration.ofHours(168), state.env.expiresAt)
        assertTrue(text.endsWith("(capped at 168h)"), text)
    }

    @Test
    fun `extend of a sleeping env skips the annotation, of a deleted env fails`() {
        state.env = state.env.copy(status = EnvStatus.SLEEPING_DESTROYED)
        extend(Duration.ofHours(1))
        assertTrue(deployer.calls.isEmpty())

        state.env = state.env.copy(status = EnvStatus.DELETED)
        assertThrows<EnvJobException> { extend(Duration.ofHours(1)) }
    }

    @Test
    fun `delete removes the namespace and marks the env deleted`() {
        assertEquals("orders-pr-42 deleted (by @asha)", delete("by @asha"))
        assertEquals(EnvStatus.DELETED, state.env.status)
        assertEquals(listOf("delete orders-pr-42"), deployer.calls)
        assertEquals("deleted" to "orders-pr-42 deleted (by @asha)", state.events.last())
        assertEquals("already deleted", delete("TTL"))
    }

    @Test
    fun `a delete that keeps failing leaves the env failed`() {
        deployer.failDelete = IllegalStateException("timeout")
        assertThrows<IllegalStateException> { delete("TTL") }
        assertEquals(EnvStatus.DELETING, state.env.status)
        DeleteEnvHandler(state, deployer).failed(JobRecord(namespace = "orders-pr-42", kind = JobKind.DELETE), "timeout")
        assertEquals(EnvStatus.FAILED, state.env.status)
        assertEquals("failed" to "orders-pr-42 failed at DELETING: timeout", state.events.last())
    }

    @Test
    fun `sleep deletes the namespace but keeps the env, and says when it comes back`() {
        val h = SleepEnvHandler(state, deployer)
        val recreateAt = Instant.parse("2026-12-07T03:15:00Z") // 08:45 IST
        val job = JobRecord(id = 3, namespace = "orders-pr-42", kind = JobKind.SLEEP,
            params = dev.tidepool.server.schedule.SleepParams(recreateAt, "Asia/Kolkata").toJson())
        assertEquals("orders-pr-42 destroyed for the night, recipe saved, auto-recreate 08:45 IST", h.run(job, "sleep"))
        assertEquals(EnvStatus.SLEEPING_DESTROYED, state.env.status)
        assertEquals(listOf("delete orders-pr-42"), deployer.calls)
        assertEquals("already asleep or gone", h.run(job, "sleep"))
    }
}
