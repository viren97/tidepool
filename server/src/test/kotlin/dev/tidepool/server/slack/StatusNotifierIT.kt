package dev.tidepool.server.slack

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.Notify
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.ServiceRef
import dev.tidepool.server.schedule.ScheduleProperties
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** `#tidepool-status` lines, service channels and the nightly summary (backlog G5). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class StatusNotifierIT @Autowired constructor(
    private val envs: EnvService,
    private val repo: EnvRepository,
    private val jobs: JobRepository,
    private val events: EventRepository,
    private val state: EnvState,
) {
    private val slack = FakeSlack()
    private val orders = TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/orders-api.yaml")).readText()).copy(notify = Notify("#orders-team"))
    private val tideFiles = TideFileSource { name, _ -> if (name == "orders-api") orders else null }
    private val schedules = ScheduleProperties(default = "night-test", definitions = mapOf("night-test" to ScheduleProperties.Definition(timezone = "Asia/Kolkata"))).toSettings()

    /** Monday 7 Dec 2026, 20:10 IST: ten minutes after the night-test schedule's destroy time. */
    private val clock = Clock.fixed(Instant.parse("2026-12-07T14:40:00Z"), ZoneOffset.UTC)
    private val notifier = StatusNotifier(slack, "#tidepool-status", repo, jobs, events, state, tideFiles, schedules,
        SlackFormat(Formats(), "https://tidepool.tide.acme.dev"), { it.run() }, clock)

    private fun publish(ns: String, type: String, message: String) =
        notifier.on(EnvEventPublished(EventRecord(id = 1, namespace = ns, type = type, message = message)))

    @Test
    fun `one line per event, threaded per env, copied to the service's channel`() {
        envs.create("wen", CreateEnvRequest(listOf(ServiceRef("orders-api", "pr-42")), name = "status-1"))
        publish("status-1", "created", "status-1 requested by @wen: orders-api:pr-42")
        publish("status-1", "warning", "ignored: not a status-channel event")
        publish("status-1", "ready", "status-1 ready in 6m05s")

        val (first, second, third, fourth) = slack.posts
        assertEquals(4, slack.posts.size)
        assertEquals("#tidepool-status" to null, first.channel to first.threadTs)
        assertEquals("🆕 status-1 requested by @wen: orders-api:pr-42 · <https://tidepool.tide.acme.dev/envs/status-1|Open>", first.text)
        assertEquals("#orders-team", second.channel)
        assertEquals(first.ts, repo.findById("status-1").get().slackStatusTs)
        assertEquals(Triple("#tidepool-status", first.ts, "🟢 status-1 ready in 6m05s · <https://tidepool.tide.acme.dev/envs/status-1|Open>"),
            Triple(third.channel, third.threadTs, third.text))
        assertEquals("#orders-team", fourth.channel)
    }

    @Test
    fun `the nightly summary counts envs destroyed and kept on each schedule, once`() {
        val far = Instant.parse("2027-01-01T00:00:00Z")
        repo.save(EnvRecord(namespace = "night-a", owner = "x", schedule = "night-test", status = EnvStatus.SLEEPING_DESTROYED, expiresAt = far))
        state.event("night-a", "destroyed", "night-a destroyed for the night")
        repo.save(EnvRecord(namespace = "night-b", owner = "y", schedule = "night-test", status = EnvStatus.READY, expiresAt = far, keepUntil = far))
        repo.save(EnvRecord(namespace = "night-c", owner = "z", schedule = "night-test", status = EnvStatus.READY, expiresAt = far))

        notifier.nightlySummary()
        notifier.nightlySummary()
        assertEquals(listOf("🌙 Destroyed 1 env for the night (night-test), kept 1 (night-b)"), slack.posts.map { it.text })
    }
}
