package dev.tidepool.server.schedule

import dev.tidepool.core.schedule.OffHours
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.CreateEnvParams
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class OffHoursSchedulerTest {
    private val ist = ZoneId.of("Asia/Kolkata")
    private fun local(s: String): Instant = LocalDateTime.parse(s).atZone(ist).toInstant()

    private var now = local("2026-12-07T10:00") // a Monday
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?) = this
    }

    private val envs = mutableMapOf<String, EnvRecord>()
    private val warnings = mutableListOf<Pair<String, Instant>>()
    private val messages = mutableListOf<String>()
    private val sleeps = mutableListOf<Pair<String, SleepParams>>()

    private val store = object : OffHoursStore {
        override fun liveEnvs() = envs.values.toList()
        override fun sleepQueued(namespace: String) = sleeps.any { it.first == namespace }
        override fun warnedSince(namespace: String, since: Instant) = warnings.any { it.first == namespace && it.second >= since }
        override fun queueSleep(namespace: String, params: SleepParams) { sleeps += namespace to params }
        override fun recreateTried(namespace: String, since: Instant) = recreates.any { it.first == namespace && it.third >= since }
        override fun queueRecreate(namespace: String, params: String) { recreates += Triple(namespace, params, now) }
    }
    private val recreates = mutableListOf<Triple<String, String, Instant>>()
    private val recipe = Recipe(listOf(ServiceImage("web", "main", "sha256:w")), null)
    private val state = object : EnvState {
        override fun env(namespace: String) = envs.getValue(namespace)
        override fun setStatus(namespace: String, status: EnvStatus, detail: String?) {}
        override fun event(namespace: String, type: String, message: String) { warnings += namespace to now; messages += message }
        override fun saveRecipe(namespace: String, recipe: Recipe) {}
        override fun recipe(namespace: String): Recipe? = recipe
        override fun setExpiry(namespace: String, expiresAt: Instant) {}
        override fun markDeleted(namespace: String) {}
        override fun wokeUp(namespace: String, at: Instant) {}
    }
    private val settings = ScheduleProperties().toSettings()
    private val scheduler = OffHoursScheduler(store, state, settings, JobProperties(), clock)

    private fun env(ns: String, created: Instant = local("2026-12-07T10:00"), schedule: String = "office-ist", status: EnvStatus = EnvStatus.READY,
                    recreate: Boolean = false, keepUntil: Instant? = null, awakeSince: Instant? = null) {
        envs[ns] = EnvRecord(namespace = ns, owner = "asha", schedule = schedule, status = status, recreateMorning = recreate,
            keepUntil = keepUntil, expiresAt = created + Duration.ofDays(7), createdAt = created, awakeSince = awakeSince)
    }

    private fun at(s: String) { now = local(s); scheduler.sweep() }

    @Test
    fun `warns from 30 minutes before, once, then puts the env to sleep at the end of the day`() {
        env("orders-pr-42")
        at("2026-12-07T19:29")
        assertTrue(messages.isEmpty())
        at("2026-12-07T19:30")
        at("2026-12-07T19:45")
        assertEquals(listOf("orders-pr-42 will be destroyed at 20:00 IST (off-hours)"), messages)
        at("2026-12-07T20:00")
        at("2026-12-07T20:01")
        assertEquals(listOf("orders-pr-42" to SleepParams(null, "Asia/Kolkata")), sleeps)
    }

    @Test
    fun `recreate-morning on a Friday asks for Monday 08-45`() {
        env("orders-pr-42", created = local("2026-12-04T10:00"), recreate = true)
        at("2026-12-04T20:00")
        assertEquals(local("2026-12-07T08:45"), sleeps.single().second.recreateAt)
    }

    @Test
    fun `a recreated env lives until the next night, and keep tonight skips one`() {
        env("woke-1", awakeSince = local("2026-12-08T08:45"))
        env("kept-1", keepUntil = local("2026-12-08T09:00"))
        at("2026-12-08T12:00")
        assertTrue(sleeps.isEmpty())
        at("2026-12-08T20:00")
        assertEquals(setOf("woke-1", "kept-1"), sleeps.map { it.first }.toSet())
    }

    @Test
    fun `always-on, asleep and deleting envs are left alone`() {
        env("qa-1", schedule = "always-on")
        env("asleep-1", status = EnvStatus.SLEEPING_DESTROYED) // no --recreate-morning
        env("going-1", status = EnvStatus.DELETING)
        env("odd-1", schedule = "nope")
        at("2026-12-07T21:00")
        assertTrue(sleeps.isEmpty())
        assertTrue(messages.isEmpty())
        at("2026-12-08T08:45")
        assertTrue(recreates.isEmpty())
    }

    @Test
    fun `recreate-morning brings the env back at 08-45 with the saved digests, once`() {
        env("orders-pr-42", recreate = true, status = EnvStatus.SLEEPING_DESTROYED)
        at("2026-12-08T08:44")
        assertTrue(recreates.isEmpty())
        at("2026-12-08T08:45")
        assertEquals(mapOf("web" to "sha256:w"), CreateEnvParams.fromJson(recreates.single().second).pinned)
        // The recreate failed and the env is asleep again: the schedule doesn't retry it this morning.
        at("2026-12-08T09:30")
        assertEquals(1, recreates.size)
    }

    @Test
    fun `schedule properties map to settings`() {
        assertEquals(ist, settings.get(null)!!.timezone)
        assertEquals(OffHours.NONE, settings.get("always-on")!!.offHours)
        assertNull(ScheduleProperties(definitions = mapOf("mine" to ScheduleProperties.Definition()), default = "mine").toSettings().get("mine")!!.timezone)
        assertThrows<IllegalArgumentException> {
            ScheduleProperties(definitions = mapOf("office-ist" to ScheduleProperties.Definition(offHours = "sleep"))).toSettings()
        }
        val weekend = ScheduleProperties.Definition(workingHours = ScheduleProperties.WorkingHours(days = listOf("SAT", "sunday")))
        assertEquals(setOf(java.time.DayOfWeek.SATURDAY, java.time.DayOfWeek.SUNDAY),
            ScheduleProperties(default = "w", definitions = mapOf("w" to weekend)).toSettings().get("w")!!.days)
        assertThrows<IllegalArgumentException> {
            ScheduleProperties(default = "w", definitions = mapOf("w" to ScheduleProperties.Definition(workingHours = ScheduleProperties.WorkingHours(listOf("MO"))))).toSettings()
        }
    }
}
