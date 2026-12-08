package dev.tidepool.server.slack

import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.schedule.OffHoursScheduler
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/** The requester's thread message follows the env (backlog G3). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class SlackThreadsIT @Autowired constructor(private val envs: EnvService, private val repo: EnvRepository) {
    @Autowired lateinit var catalog: dev.tidepool.server.api.ServiceCatalog
    @Autowired lateinit var schedules: dev.tidepool.server.schedule.ScheduleProperties

    private val slack = FakeSlack()
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val commands by lazy { TideCommands(envs, slack, format, TideActions(envs, format), catalog, schedules.toSettings()) }
    private val threads = SlackThreads(envs, repo, slack, TideActions(envs, format)) { it.run() }

    private fun event(ns: String, type: String, message: String) = EnvEventPublished(EventRecord(id = 1, namespace = ns, type = type, message = message))

    @Test
    fun `the tracking message is edited on events and while a build runs, and the owner is mentioned on the night warning`() {
        commands.handle(SlackCaller("U-rhea", "rhea", "rhea@acme.com", null), "C9", "up orders-api:pr-42 --name thread-1")
        val ts = slack.posts.single().ts

        repo.save(repo.findById("thread-1").get().copy(status = EnvStatus.WAITING_FOR_BUILD,
            statusDetail = "orders-api:pr-42 build 3/5 · https://github.com/acme/orders-api/actions/runs/8"))
        threads.on(event("thread-1", "waiting_for_build", "thread-1 waiting"))
        val update = slack.updates.single()
        assertEquals("C9" to ts, update.channel to update.ts)
        assertTrue(update.text.startsWith("🔨 *thread-1* · @rhea · WAITING_FOR_BUILD"), update.text)
        assertTrue(update.text.contains("build 3/5 · <https://github.com/acme/orders-api/actions/runs/8|View run>"), update.text)

        threads.refreshBuilding()
        assertEquals(1, slack.updates.size, "unchanged text isn't sent again")
        repo.save(repo.findById("thread-1").get().copy(statusDetail = "orders-api:pr-42 build 4/5"))
        threads.refreshBuilding()
        assertTrue(slack.updates.last().text.contains("build 4/5"))

        threads.on(event("thread-1", OffHoursScheduler.WARNING, "thread-1 will be destroyed at 20:00 IST (off-hours)"))
        val warning = slack.posts.last()
        assertEquals(ts, warning.threadTs)
        assertEquals("<@U-rhea> thread-1 will be destroyed at 20:00 IST (off-hours)", warning.text)

        repo.save(repo.findById("thread-1").get().copy(status = EnvStatus.DELETED))
        threads.on(event("thread-1", "deleted", "thread-1 deleted"))
        assertEquals("🗑 *thread-1* deleted", slack.updates.last().text)
    }

    @Test
    fun `envs not started from Slack are left alone`() {
        envs.create("sam", dev.tidepool.server.envs.CreateEnvRequest(listOf(dev.tidepool.server.envs.ServiceRef("web")), name = "thread-2"))
        threads.on(event("thread-2", "ready", "thread-2 ready"))
        assertEquals(0, slack.updates.size + slack.posts.size)
    }
}
