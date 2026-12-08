package dev.tidepool.server.slack

import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.schedule.OffHoursScheduler
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/** Buttons on Slack messages (backlog G4). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class TideActionsIT @Autowired constructor(
    private val envs: EnvService,
    private val repo: EnvRepository,
    private val state: EnvState,
    private val jobs: JobRepository,
) {
    @Autowired lateinit var catalog: dev.tidepool.server.api.ServiceCatalog
    @Autowired lateinit var schedules: dev.tidepool.server.schedule.ScheduleProperties

    private val slack = FakeSlack()
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val actions = TideActions(envs, format)
    private val commands by lazy { TideCommands(envs, slack, format, actions, catalog, schedules.toSettings()) }
    private fun caller(h: String) = SlackCaller("U-$h", h, "$h@acme.com", null)

    @Test
    fun `buttons fit the env's state and run as the person who clicked`() {
        commands.handle(caller("tara"), "C1", "up web --name btn-1")
        assertEquals(listOf(TideActions.OPEN, TideActions.EXTEND, TideActions.KEEP, TideActions.DELETE), slack.posts.single().buttons)

        repo.save(repo.findById("btn-1").get().copy(status = EnvStatus.READY))
        state.saveRecipe("btn-1", Recipe(listOf(ServiceImage("web", "main", "sha256:w")), null))
        val ready = actions.threadMessage(envs.get("btn-1"))
        assertTrue(ready.blocks.size == 2 && ready.text.startsWith("🟢"))

        assertEquals("Extending btn-1 by 24h", actions.handle(caller("uma"), TideActions.EXTEND, "btn-1"))
        assertEquals("Refreshing btn-1 with the latest images", actions.handle(caller("uma"), TideActions.REFRESH, "btn-1"))
        assertEquals(listOf(JobKind.REFRESH, JobKind.EXTEND), jobs.findByNamespaceOrderByIdDesc("btn-1").take(2).map { it.kind })
        assertTrue(actions.handle(caller("uma"), TideActions.KEEP, "btn-1").startsWith("btn-1 kept tonight by @uma"))
        assertEquals("Only @tara or an admin can delete btn-1", actions.handle(caller("uma"), TideActions.DELETE, "btn-1"))
        assertEquals("btn-1 is running, not asleep: use refresh", actions.handle(caller("tara"), TideActions.RECREATE, "btn-1"))
        assertEquals("Deleting btn-1", actions.handle(caller("tara"), TideActions.DELETE, "btn-1"))

        repo.save(repo.findById("btn-1").get().copy(status = EnvStatus.SLEEPING_DESTROYED))
        assertEquals(listOf(TideActions.OPEN, TideActions.RECREATE, TideActions.DELETE),
            actions.threadMessage(envs.get("btn-1")).blocks.filterIsInstance<com.slack.api.model.block.ActionsBlock>().single().elements
                .map { (it as com.slack.api.model.block.element.ButtonElement).actionId })
    }

    @Test
    fun `the night warning reply offers keep and destroy`() {
        commands.handle(caller("vik"), "C1", "up web --name btn-2")
        SlackThreads(envs, repo, slack, actions) { it.run() }
            .on(EnvEventPublished(EventRecord(id = 1, namespace = "btn-2", type = OffHoursScheduler.WARNING, message = "btn-2 will be destroyed at 20:00 IST")))
        assertEquals(listOf(TideActions.KEEP, TideActions.DELETE), slack.posts.last().buttons)
        assertEquals(listOf(TideActions.OPEN, TideActions.EXTEND, TideActions.KEEP, TideActions.DELETE), slack.updates.last().buttons)
    }
}
