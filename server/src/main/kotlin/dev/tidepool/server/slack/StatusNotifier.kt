package dev.tidepool.server.slack

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.schedule.OffHours
import dev.tidepool.core.schedule.ScheduleSettings
import dev.tidepool.server.envs.CreateEnvParams
import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.event.TransactionalEventListener
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * `#tidepool-status` (MVP.md §7, backlog G5): one line per env event, the env's first line starting a thread that
 * the rest reply in. A service's `notify.channel` gets the lines of envs that run it. At each schedule's destroy
 * time, one summary of the night.
 */
class StatusNotifier(
    private val api: SlackApi,
    private val channel: String,
    private val repo: EnvRepository,
    private val jobs: JobRepository,
    private val events: EventRepository,
    private val state: EnvState,
    private val tideFiles: TideFileSource,
    private val schedules: ScheduleSettings,
    private val format: SlackFormat,
    private val executor: Executor,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val serviceChannels = ConcurrentHashMap<String, Pair<String?, Instant>>()
    private val summarized = ConcurrentHashMap<String, LocalDate>()

    @TransactionalEventListener(fallbackExecution = true)
    fun on(published: EnvEventPublished) {
        val event = published.event
        val emoji = EMOJI[event.type] ?: return
        executor.execute {
            try {
                val env = repo.findById(event.namespace).orElse(null) ?: return@execute
                val line = "$emoji ${event.message} · <${format.envUrl(env.namespace)}|Open>"
                val ts = env.slackStatusTs
                if (ts == null) {
                    val posted = api.post(channel, SlackMessage(line))
                    repo.save(repo.findById(env.namespace).get().copy(slackStatusTs = posted))
                } else {
                    api.post(channel, SlackMessage(line), threadTs = ts)
                }
                serviceChannelsOf(env).forEach { api.post(it, SlackMessage(line)) }
            } catch (e: Exception) {
                log.warn("Couldn't post {} of {} to {}: {}", event.type, event.namespace, channel, e.message)
            }
        }
    }

    /** `🌙 Destroyed 12 envs for the night, kept 2 (orders-pr-42, qa-checkout)`, 5–30 min after each schedule's end. */
    @Scheduled(fixedDelayString = "\${tidepool.reaper.interval:60s}", initialDelayString = "\${tidepool.reaper.interval:60s}")
    fun nightlySummary() {
        val now = clock.instant()
        for (schedule in schedules.definitions.values) {
            val zone = schedule.timezone ?: continue // `requester` schedules have no single night
            if (schedule.offHours != OffHours.DESTROY) continue
            val today = now.atZone(zone).toLocalDate()
            if (today.dayOfWeek !in schedule.days || today in schedule.holidays || summarized[schedule.name] == today) continue
            val end = ZonedDateTime.of(today, schedule.end, zone).toInstant()
            if (now < end + Duration.ofMinutes(5) || now >= end + Duration.ofMinutes(30)) continue
            summarized[schedule.name] = today
            val onSchedule = repo.findByStatusNotOrderByCreatedAt().filter { it.schedule == schedule.name }
            val destroyed = onSchedule.count { it.status == EnvStatus.SLEEPING_DESTROYED && events.existsByNamespaceAndTypeAndCreatedAtGreaterThanEqual(it.namespace, "destroyed", end - Duration.ofMinutes(10)) }
            val kept = onSchedule.filter { it.status != EnvStatus.SLEEPING_DESTROYED && (it.keepUntil ?: Instant.MIN) > now }.map { it.namespace }
            if (destroyed == 0 && kept.isEmpty()) continue
            val text = "🌙 Destroyed $destroyed env${if (destroyed == 1) "" else "s"} for the night (${schedule.name})" +
                if (kept.isEmpty()) "" else ", kept ${kept.size} (${kept.joinToString(", ")})"
            runCatching { api.post(channel, SlackMessage(text)) }.onFailure { log.warn("Couldn't post the nightly summary: {}", it.message) }
        }
    }

    /** The `notify.channel` of each service the env runs (deployed images, or what was requested), read at most every 10 min. */
    private fun serviceChannelsOf(env: EnvRecord): Set<String> {
        val names = state.recipe(env.namespace)?.services?.map { it.name }
            ?: jobs.findByNamespaceOrderByIdDesc(env.namespace).lastOrNull { it.kind == JobKind.CREATE }
                ?.let { CreateEnvParams.fromJson(it.params).services.map { s -> s.name } }.orEmpty()
        return names.mapNotNull { name ->
            val cached = serviceChannels[name]
            if (cached != null && cached.second > clock.instant()) return@mapNotNull cached.first
            val found = runCatching { tideFiles.load(name, null)?.notify?.channel }.getOrNull()
            serviceChannels[name] = found to clock.instant().plus(Duration.ofMinutes(10))
            found
        }.filter { it != channel }.toSet()
    }

    companion object {
        /** MVP.md §7's table, plus keeps and extensions. */
        val EMOJI = mapOf(
            "created" to "🆕", "waiting_for_build" to "🔨", "ready" to "🟢", "failed" to "🔴", "refreshed" to "🔄",
            "expiring" to "⏰", "offhours_warning" to "🌙", "destroyed" to "😴", "recreated" to "🌅", "deleted" to "🗑",
            "kept" to "🌙", "extended" to "⏩", "retried" to "🔁",
        )
    }
}
