package dev.tidepool.server.envs

import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class TtlReaperTest {
    private val t0 = Instant.parse("2026-12-07T10:00:00Z")
    private var now = t0
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }

    private val envs = mutableMapOf<String, EnvRecord>()
    private val events = mutableListOf<Triple<String, String, Instant>>()
    private val deletes = mutableListOf<Pair<String, String>>()

    private val store = object : ReaperStore {
        override fun liveEnvs() = envs.values.filter { it.status != EnvStatus.DELETED }
        override fun deleteQueued(namespace: String) = deletes.any { it.first == namespace }
        override fun warnedSince(namespace: String, since: Instant) =
            events.any { it.first == namespace && it.second == TtlReaper.EXPIRING && it.third >= since }
        override fun queueDelete(namespace: String, reason: String) { deletes += namespace to reason }
    }
    private val state = object : EnvState {
        override fun env(namespace: String) = envs.getValue(namespace)
        override fun setStatus(namespace: String, status: EnvStatus, detail: String?) {}
        override fun event(namespace: String, type: String, message: String) { events += Triple(namespace, type, now); messages += message }
        override fun saveRecipe(namespace: String, recipe: Recipe) {}
        override fun recipe(namespace: String): Recipe? = null
        override fun setExpiry(namespace: String, expiresAt: Instant) {}
        override fun markDeleted(namespace: String) {}
        override fun wokeUp(namespace: String, at: Instant) {}
    }
    private val messages = mutableListOf<String>()
    private val reaper = TtlReaper(store, state, JobProperties(), clock = clock)

    private fun env(ns: String, expiresIn: Duration, status: EnvStatus = EnvStatus.READY) {
        envs[ns] = EnvRecord(namespace = ns, owner = "asha", schedule = "office-ist", status = status, expiresAt = t0 + expiresIn)
    }

    @Test
    fun `warns once an hour before, then deletes at TTL`() {
        env("orders-pr-42", Duration.ofMinutes(90))
        reaper.sweep()
        assertTrue(events.isEmpty())

        now = t0 + Duration.ofMinutes(30)
        reaper.sweep()
        now = t0 + Duration.ofMinutes(31)
        reaper.sweep()
        assertEquals(listOf("orders-pr-42 expires in 1h"), messages)

        now = t0 + Duration.ofMinutes(90)
        reaper.sweep()
        reaper.sweep()
        assertEquals(listOf("orders-pr-42" to "TTL"), deletes)
        assertEquals(listOf(TtlReaper.EXPIRING, TtlReaper.EXPIRED), events.map { it.second })
        assertEquals("orders-pr-42 reached its TTL; deleting", messages.last())
    }

    @Test
    fun `an extended env is warned again before its new TTL`() {
        env("orders-pr-42", Duration.ofMinutes(45))
        reaper.sweep()
        assertEquals("orders-pr-42 expires in 45m", messages.single())

        env("orders-pr-42", Duration.ofHours(24) + Duration.ofMinutes(45)) // extend 24h
        now = t0 + Duration.ofHours(24) + Duration.ofMinutes(15)
        reaper.sweep()
        assertEquals(listOf("orders-pr-42 expires in 45m", "orders-pr-42 expires in 30m"), messages)
    }

    @Test
    fun `sleeping envs past TTL are deleted too, deleting ones are left alone`() {
        env("asleep-1", Duration.ofMinutes(-1), EnvStatus.SLEEPING_DESTROYED)
        env("going-1", Duration.ofMinutes(-1), EnvStatus.DELETING)
        env("gone-1", Duration.ofMinutes(-1), EnvStatus.DELETED)
        reaper.sweep()
        assertEquals(listOf("asleep-1" to "TTL"), deletes)
    }

    @Test
    fun `nothing happens while the job runner is off`() {
        env("orders-pr-42", Duration.ofMinutes(-1))
        TtlReaper(store, state, JobProperties(enabled = false), clock = clock).tick()
        assertTrue(deletes.isEmpty())
    }
}
