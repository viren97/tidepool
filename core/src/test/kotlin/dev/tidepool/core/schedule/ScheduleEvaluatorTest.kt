package dev.tidepool.core.schedule

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class ScheduleEvaluatorTest {

    private val ist = ZoneId.of("Asia/Kolkata")
    private val ny = ZoneId.of("America/New_York")

    private val office = ScheduleDefinition(
        name = "office-ist",
        timezone = ist,
        holidays = setOf(LocalDate.parse("2026-12-25")),
    )
    private val usEast = ScheduleDefinition(
        name = "us-east",
        timezone = ny,
        start = LocalTime.of(8, 0),
        end = LocalTime.of(19, 0),
    )
    private val alwaysOn = ScheduleDefinition(name = "always-on", timezone = null, offHours = OffHours.NONE)

    private val settings = ScheduleSettings(
        default = "office-ist",
        definitions = listOf(office, usEast, alwaysOn).associateBy { it.name },
    )
    private val evaluator = ScheduleEvaluator(settings)

    private fun local(s: String, zone: ZoneId = ist): Instant = LocalDateTime.parse(s).atZone(zone).toInstant()

    private fun env(created: Instant, ttl: Duration = Duration.ofDays(7), keepUntil: Instant? = null, recreate: Boolean = false) =
        EnvScheduleState(created, created + ttl, keepUntil, recreate)

    @Test
    fun `env created during working hours is warned and destroyed at the end of the day`() {
        val plan = evaluator.plan(office, env(local("2026-12-07T10:00"))) // a Monday
        assertEquals(local("2026-12-07T19:30"), plan.warnAt)
        assertEquals(local("2026-12-07T20:00"), plan.destroyAt)
        assertNull(plan.recreateAt)
    }

    @Test
    fun `env created during off-hours gets the grace period`() {
        val plan = evaluator.plan(office, env(local("2026-12-07T21:00")))
        assertEquals(local("2026-12-07T23:00"), plan.destroyAt)
        assertEquals(local("2026-12-07T22:30"), plan.warnAt)
    }

    @Test
    fun `grace that ends inside working hours pushes nothing`() {
        // Created 08:30, grace ends 10:30 (working), so the normal end of day applies.
        assertEquals(local("2026-12-07T20:00"), evaluator.plan(office, env(local("2026-12-07T08:30"))).destroyAt)
    }

    @Test
    fun `warning never comes before creation`() {
        val plan = evaluator.plan(office, env(local("2026-12-07T19:50")))
        // 19:50 + 2h grace = 21:50, already off-hours.
        assertEquals(local("2026-12-07T21:50"), plan.destroyAt)
        assertEquals(local("2026-12-07T21:20"), plan.warnAt)
    }

    @Test
    fun `friday env with recreate-morning comes back before monday`() {
        val plan = evaluator.plan(office, env(local("2026-12-04T10:00"), recreate = true)) // a Friday
        assertEquals(local("2026-12-04T20:00"), plan.destroyAt)
        assertEquals(local("2026-12-07T08:45"), plan.recreateAt)
    }

    @Test
    fun `holidays are skipped for recreate and count as off-hours`() {
        val beforeXmas = evaluator.plan(office, env(local("2026-12-24T10:00"), recreate = true))
        assertEquals(local("2026-12-24T20:00"), beforeXmas.destroyAt)
        assertEquals(local("2026-12-28T08:45"), beforeXmas.recreateAt)

        val onXmas = evaluator.plan(office, env(local("2026-12-25T10:00")))
        assertEquals(local("2026-12-25T12:00"), onXmas.destroyAt)
    }

    @Test
    fun `TTL that ends first wins over the schedule`() {
        val plan = evaluator.plan(office, env(local("2026-12-07T10:00"), ttl = Duration.ofHours(4)))
        assertEquals(SchedulePlan(null, null, null), plan)
    }

    @Test
    fun `no recreate after the TTL has ended`() {
        val plan = evaluator.plan(office, env(local("2026-12-04T10:00"), ttl = Duration.ofDays(2), recreate = true))
        assertEquals(local("2026-12-04T20:00"), plan.destroyAt)
        assertNull(plan.recreateAt)
    }

    @Test
    fun `keep tonight skips one night`() {
        val created = local("2026-12-07T10:00")
        val keepUntil = evaluator.keepTonightUntil(office, env(created), now = local("2026-12-07T12:00"))
        assertEquals(local("2026-12-08T09:00"), keepUntil)
        assertEquals(local("2026-12-08T20:00"), evaluator.plan(office, env(created, keepUntil = keepUntil)).destroyAt)
    }

    @Test
    fun `keep tonight asked during off-hours keeps until the next morning`() {
        val created = local("2026-12-04T19:00") // Friday
        assertEquals(local("2026-12-07T09:00"), evaluator.keepTonightUntil(office, env(created), now = local("2026-12-04T21:30")))
    }

    @Test
    fun `always-on schedule never destroys`() {
        assertEquals(SchedulePlan(null, null, null), evaluator.plan(alwaysOn, env(local("2026-12-07T10:00"))))
    }

    @Test
    fun `daylight saving starts over the weekend in New York`() {
        // DST starts Sunday 2027-03-14. Friday ends at 19:00 EST, Monday starts at 08:00 EDT.
        val plan = evaluator.plan(usEast, env(local("2027-03-12T10:00", ny), recreate = true))
        assertEquals(Instant.parse("2027-03-13T00:00:00Z"), plan.destroyAt)
        assertEquals(Instant.parse("2027-03-15T11:45:00Z"), plan.recreateAt)
    }

    @Test
    fun `daylight saving ends over the weekend in New York`() {
        // DST ends Sunday 2026-11-01. Friday ends at 19:00 EDT, Monday starts at 08:00 EST.
        val plan = evaluator.plan(usEast, env(local("2026-10-30T10:00", ny), recreate = true))
        assertEquals(Instant.parse("2026-10-30T23:00:00Z"), plan.destroyAt)
        assertEquals(Instant.parse("2026-11-02T12:45:00Z"), plan.recreateAt)
    }

    @Test
    fun `a start time inside the spring-forward gap moves forward by the gap`() {
        val night = ScheduleDefinition("night", ny, days = DayOfWeek.entries.toSet(), start = LocalTime.of(2, 30), end = LocalTime.of(5, 0))
        val ev = ScheduleEvaluator(settings.copy(definitions = settings.definitions + ("night" to night)))
        // 02:30 doesn't exist on 2027-03-14; it becomes 03:30 EDT.
        val keepUntil = ev.keepTonightUntil(night, env(local("2027-03-13T06:00", ny)), now = local("2027-03-13T06:00", ny))
        assertEquals(Instant.parse("2027-03-14T07:30:00Z"), keepUntil)
    }

    @Test
    fun `requester timezone is used when the schedule has none`() {
        val requester = ScheduleDefinition("mine", timezone = null)
        val created = local("2026-12-07T10:00", ny)
        val plan = evaluator.plan(requester, EnvScheduleState(created, created + Duration.ofDays(1), requesterZone = ny))
        assertEquals(local("2026-12-07T20:00", ny), plan.destroyAt)
    }

    @Test
    fun `is working respects days, hours and holidays`() {
        assertTrue(evaluator.isWorking(office, ist, local("2026-12-07T09:00")))
        assertFalse(evaluator.isWorking(office, ist, local("2026-12-07T20:00")))
        assertFalse(evaluator.isWorking(office, ist, local("2026-12-05T12:00"))) // Saturday
        assertFalse(evaluator.isWorking(office, ist, local("2026-12-25T12:00"))) // holiday
    }

    @Test
    fun `keep limits`() {
        assertNull(evaluator.keepRefusal(1))
        assertEquals("You've used 2 of 2 keeps this week", evaluator.keepRefusal(2))
        assertEquals("Keeping envs overnight is turned off",
            ScheduleEvaluator(settings.copy(allowKeepTonight = false)).keepRefusal(0))
        assertEquals(local("2026-12-07T00:00"), evaluator.weekStart(local("2026-12-10T15:00"), ist))
    }

    @Test
    fun `settings check their default and hours`() {
        assertThrows<IllegalArgumentException> { settings.copy(default = "nope") }
        assertThrows<IllegalArgumentException> { office.copy(start = LocalTime.of(20, 0), end = LocalTime.of(9, 0)) }
        assertEquals(office, settings.get(null))
        assertEquals(usEast, settings.get("us-east"))
    }
}
