package dev.tidepool.core.schedule

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/** What happens to an env outside working hours (MVP.md §3.5). */
enum class OffHours { DESTROY, NONE }

/** One named schedule from `schedules.definitions` (MVP.md §3.5). */
data class ScheduleDefinition(
    val name: String,
    /** Null means "requester": use the env creator's Slack timezone. */
    val timezone: ZoneId?,
    val days: Set<DayOfWeek> = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
    val start: LocalTime = LocalTime.of(9, 0),
    val end: LocalTime = LocalTime.of(20, 0),
    val offHours: OffHours = OffHours.DESTROY,
    val warnBefore: Duration = Duration.ofMinutes(30),
    /** Whole days that count as off-hours, in the schedule's timezone. */
    val holidays: Set<LocalDate> = emptySet(),
) {
    init {
        require(offHours == OffHours.NONE || start < end) { "schedule $name: start must be before end" }
    }
}

/** `schedules` from config. */
data class ScheduleSettings(
    val default: String,
    val definitions: Map<String, ScheduleDefinition>,
    /** An env created late is never destroyed within this long of creation. */
    val graceAfterCreate: Duration = Duration.ofHours(2),
    val allowKeepTonight: Boolean = true,
    val maxKeepsPerUserPerWeek: Int = 2,
    /** `--recreate-morning` envs are rebuilt this long before working hours start. */
    val recreateLead: Duration = Duration.ofMinutes(15),
) {
    init {
        require(default in definitions) { "default schedule '$default' is not defined" }
    }

    fun get(name: String?): ScheduleDefinition? = definitions[name ?: default]
}

/** The schedule facts of one env that the evaluator needs. */
data class EnvScheduleState(
    val createdAt: Instant,
    /** TTL end. */
    val expiresAt: Instant,
    /** Set by `/tide keep --tonight`: no off-hours destroy before this instant. */
    val keepUntil: Instant? = null,
    val recreateMorning: Boolean = false,
    /** Creator's Slack timezone, used by schedules with `timezone: requester`. */
    val requesterZone: ZoneId? = null,
)

/**
 * When an env will be warned, destroyed for the night and recreated. Null times mean "never by schedule".
 * [destroyAt] is already capped: if the TTL ends first, the env is deleted at TTL and nothing is scheduled.
 */
data class SchedulePlan(
    val warnAt: Instant?,
    val destroyAt: Instant?,
    val recreateAt: Instant?,
)

/**
 * Works out schedule times with `java.time` in the schedule's zone, so daylight-saving changes and
 * holidays are handled by the calendar, not by fixed offsets (MVP.md §3.5). Pure functions.
 */
class ScheduleEvaluator(private val settings: ScheduleSettings) {

    fun plan(schedule: ScheduleDefinition, env: EnvScheduleState): SchedulePlan {
        if (schedule.offHours == OffHours.NONE) return SchedulePlan(null, null, null)
        val zone = zoneOf(schedule, env)
        var notBefore = env.createdAt + settings.graceAfterCreate
        env.keepUntil?.let { if (it > notBefore) notBefore = it }
        val destroyAt = firstOffHoursAtOrAfter(schedule, zone, notBefore)
        if (destroyAt >= env.expiresAt) return SchedulePlan(null, null, null)
        val warnAt = maxOf(destroyAt - schedule.warnBefore, env.createdAt)
        val recreateAt = if (env.recreateMorning) {
            (nextWorkingStart(schedule, zone, destroyAt) - settings.recreateLead).takeIf { it < env.expiresAt }
        } else {
            null
        }
        return SchedulePlan(warnAt, destroyAt, recreateAt)
    }

    /** `keep --tonight`: the instant to store as `keepUntil`, i.e. the start of the next working period after tonight. */
    fun keepTonightUntil(schedule: ScheduleDefinition, env: EnvScheduleState, now: Instant): Instant {
        val zone = zoneOf(schedule, env)
        return nextWorkingStart(schedule, zone, firstOffHoursAtOrAfter(schedule, zone, now))
    }

    /** Null when the user may keep the env tonight, else the reason they may not. */
    fun keepRefusal(keepsThisWeek: Int): String? = when {
        !settings.allowKeepTonight -> "Keeping envs overnight is turned off"
        keepsThisWeek >= settings.maxKeepsPerUserPerWeek ->
            "You've used $keepsThisWeek of ${settings.maxKeepsPerUserPerWeek} keeps this week"
        else -> null
    }

    /** Monday 00:00 of [now]'s week in [zone]: where the weekly keep count starts. */
    fun weekStart(now: Instant, zone: ZoneId): Instant =
        now.atZone(zone).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant()

    fun isWorking(schedule: ScheduleDefinition, zone: ZoneId, at: Instant): Boolean {
        val local = at.atZone(zone)
        if (!isWorkingDay(schedule, local.toLocalDate())) return false
        return at >= at(local.toLocalDate(), schedule.start, zone) && at < at(local.toLocalDate(), schedule.end, zone)
    }

    private fun firstOffHoursAtOrAfter(schedule: ScheduleDefinition, zone: ZoneId, t: Instant): Instant =
        if (isWorking(schedule, zone, t)) at(t.atZone(zone).toLocalDate(), schedule.end, zone) else t

    private fun nextWorkingStart(schedule: ScheduleDefinition, zone: ZoneId, after: Instant): Instant {
        var date = after.atZone(zone).toLocalDate()
        repeat(MAX_DAYS_AHEAD) {
            if (isWorkingDay(schedule, date)) {
                val start = at(date, schedule.start, zone)
                if (start > after) return start
            }
            date = date.plusDays(1)
        }
        error("schedule ${schedule.name} has no working day in the next $MAX_DAYS_AHEAD days")
    }

    private fun isWorkingDay(schedule: ScheduleDefinition, date: LocalDate) =
        date.dayOfWeek in schedule.days && date !in schedule.holidays

    /** A local time that falls in a daylight-saving gap moves forward by the gap, as `ZonedDateTime.of` does. */
    private fun at(date: LocalDate, time: LocalTime, zone: ZoneId): Instant = ZonedDateTime.of(date, time, zone).toInstant()

    private fun zoneOf(schedule: ScheduleDefinition, env: EnvScheduleState): ZoneId =
        schedule.timezone ?: env.requesterZone ?: ZoneId.of("UTC")

    private companion object {
        const val MAX_DAYS_AHEAD = 400
    }
}
