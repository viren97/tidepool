package dev.tidepool.server.schedule

import dev.tidepool.core.schedule.OffHours
import dev.tidepool.core.schedule.ScheduleDefinition
import dev.tidepool.core.schedule.ScheduleSettings
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** `tidepool.schedules` in `values.yaml`, as MVP.md §3.5 writes it. Defaults: `office-ist` and `always-on`. */
@ConfigurationProperties("tidepool.schedules")
data class ScheduleProperties(
    val default: String = "office-ist",
    val definitions: Map<String, Definition> = mapOf(
        "office-ist" to Definition(timezone = "Asia/Kolkata"),
        "always-on" to Definition(offHours = "none"),
    ),
    val graceAfterCreate: Duration = Duration.ofHours(2),
    val allowKeepTonight: Boolean = true,
    val maxKeepsPerUserPerWeek: Int = 2,
) {
    data class Definition(
        /** A zone id, or `requester` (the creator's Slack timezone). */
        val timezone: String = "requester",
        val workingHours: WorkingHours = WorkingHours(),
        /** `destroy` or `none`. */
        val offHours: String = "destroy",
        val warnBefore: Duration = Duration.ofMinutes(30),
        val holidays: List<LocalDate> = emptyList(),
    )

    data class WorkingHours(
        /** `MON` … `SUN` as in MVP.md §3.5, or full names. */
        val days: List<String> = listOf("MON", "TUE", "WED", "THU", "FRI"),
        val start: LocalTime = LocalTime.of(9, 0),
        val end: LocalTime = LocalTime.of(20, 0),
    )

    fun toSettings() = ScheduleSettings(
        default = default,
        definitions = definitions.mapValues { (name, d) ->
            ScheduleDefinition(
                name = name,
                timezone = d.timezone.takeUnless { it == "requester" }?.let(ZoneId::of),
                days = d.workingHours.days.map { day(name, it) }.toSet(),
                start = d.workingHours.start,
                end = d.workingHours.end,
                offHours = when (d.offHours.lowercase()) {
                    "destroy" -> OffHours.DESTROY
                    "none" -> OffHours.NONE
                    else -> throw IllegalArgumentException("tidepool.schedules.definitions.$name.off-hours must be destroy or none")
                },
                warnBefore = d.warnBefore,
                holidays = d.holidays.toSet(),
            )
        },
        graceAfterCreate = graceAfterCreate,
        allowKeepTonight = allowKeepTonight,
        maxKeepsPerUserPerWeek = maxKeepsPerUserPerWeek,
    )

    private fun day(schedule: String, text: String): DayOfWeek =
        DayOfWeek.entries.firstOrNull { text.length >= 3 && it.name.startsWith(text.uppercase()) }
            ?: throw IllegalArgumentException("tidepool.schedules.definitions.$schedule.working-hours.days: \"$text\" isn't a day (MON … SUN)")
}
