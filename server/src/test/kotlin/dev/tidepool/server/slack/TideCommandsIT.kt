package dev.tidepool.server.slack

import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/** `/tide` commands against the real env service and Postgres, Slack faked (backlog G1, G2). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class TideCommandsIT @Autowired constructor(private val envs: EnvService, private val repo: EnvRepository, private val state: EnvState) {
    @Autowired lateinit var catalog: dev.tidepool.server.api.ServiceCatalog
    @Autowired lateinit var schedules: dev.tidepool.server.schedule.ScheduleProperties

    private val slack = FakeSlack(failPostsTo = setOf("GPRIVATE"))
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val commands by lazy { TideCommands(envs, slack, format, TideActions(envs, format), catalog, schedules.toSettings()) }
    private fun caller(handle: String) = SlackCaller("U-$handle", handle, "$handle@acme.com", null)

    @Test
    fun `help lists every command and explains one`() {
        val all = commands.handle(caller("asha"), "C1", "").text
        assertTrue(all.contains("/tide up <svc[:tag]>") && all.contains("/tide schedule"), all)
        val up = commands.handle(caller("asha"), "C1", "help up").text
        assertTrue(up.contains("Creates an env in a new namespace") && up.contains("Example: `/tide up orders-api:pr-42"), up)
        assertEquals("Unknown command \"upp\". Did you mean \"up\"?", commands.handle(caller("asha"), "C1", "upp web").text)
    }

    @Test
    fun `up queues the env and posts its tracking message in the channel`() {
        val reply = commands.handle(caller("noor"), "C1", "up orders-api:pr-42 web --name slack-up-1 --ttl 48h --recreate-morning").text
        assertEquals("Creating *slack-up-1*: follow it in the channel or at https://tidepool.tide.acme.dev/envs/slack-up-1", reply)
        val env = repo.findById("slack-up-1").get()
        assertEquals("noor", env.owner)
        assertTrue(env.recreateMorning)
        val post = slack.posts.single()
        assertEquals("C1" to post.ts, env.slackChannel to env.slackThreadTs)
        assertTrue(post.text.startsWith("⏳ *slack-up-1* · @noor · PENDING · TTL 1d 23h left"), post.text)

        assertTrue(commands.handle(caller("noor"), "C1", "up web --name slack-up-1").text.startsWith("Namespace slack-up-1 already exists (owner @noor)"))
    }

    @Test
    fun `up in a channel the bot can't post to answers the requester directly`() {
        val reply = commands.handle(caller("omar"), "GPRIVATE", "up web --name slack-up-2").text
        assertTrue(reply.contains("*slack-up-2* · @omar") && reply.contains("Invite @tidepool"), reply)
    }

    @Test
    fun `ls, status and urls`() {
        commands.handle(caller("pia"), "C1", "up web --name slack-ls-1")
        repo.save(repo.findById("slack-ls-1").get().copy(status = EnvStatus.READY))
        state.saveRecipe("slack-ls-1", Recipe(listOf(ServiceImage("web", "main", "sha256:1a2b3c4d5e6f7a8b")), null))

        val mine = commands.handle(caller("pia"), "C1", "ls --mine").text
        assertTrue(mine.contains("🟢 <https://tidepool.tide.acme.dev/envs/slack-ls-1|slack-ls-1> · @pia · READY"), mine)
        assertEquals("No envs. Create one with `/tide up <service>`", commands.handle(caller("nobody"), "C1", "ls --mine").text)

        val status = commands.handle(caller("pia"), "C1", "status slack-ls-1").text
        assertTrue(status.contains("`web:main` ✅ 1a2b3c4d5e6f") && status.contains("kubectl -n slack-ls-1 get pods"), status)
        assertEquals("slack-ls-1 has no public URLs yet", commands.handle(caller("pia"), "C1", "urls slack-ls-1").text)
        assertEquals("No Tidepool env named slack-ls-2. Did you mean slack-ls-1?", commands.handle(caller("pia"), "C1", "status slack-ls-2").text)
    }

    @Test
    fun `refresh, extend, down, logs, keep and recreate`() {
        val q = caller("quinn")
        commands.handle(q, "C1", "up web --name slack-g6-1")
        assertEquals("slack-g6-1 hasn't finished its first deploy yet", commands.handle(q, "C1", "refresh slack-g6-1").text)
        state.saveRecipe("slack-g6-1", Recipe(listOf(ServiceImage("web", "main", "sha256:w")), null))
        assertEquals("Refreshing *slack-g6-1* with web:pr-7, data reset", commands.handle(q, "C1", "refresh slack-g6-1 web:pr-7 --reset-data").text)
        assertEquals("Refreshing *slack-g6-1* with the latest images", commands.handle(q, "C1", "refresh slack-g6-1").text)
        assertEquals("Extending *slack-g6-1* by 24h", commands.handle(q, "C1", "extend slack-g6-1 24h").text)
        assertEquals("Extending *slack-g6-1* by 2d", commands.handle(q, "C1", "extend slack-g6-1 2d").text)

        val down = commands.handle(q, "C1", "down slack-g6-1")
        assertEquals("Delete *slack-g6-1*? Its namespace and data go away.", down.text)
        assertEquals(2, down.blocks.size)
        assertTrue(commands.handle(q, "C1", "down slack-g6-9").text.startsWith("No Tidepool env named slack-g6-9"))

        assertEquals("<https://tidepool.tide.acme.dev/envs/slack-g6-1/logs/web|web logs in slack-g6-1>\n`kubectl -n slack-g6-1 logs deploy/web -f`",
            commands.handle(q, "C1", "logs slack-g6-1 web").text)
        assertTrue(commands.handle(q, "C1", "keep slack-g6-1 --tonight").text.startsWith("slack-g6-1 kept tonight by @quinn"))
        assertEquals("keep needs --tonight: /tide keep slack-g6-1 --tonight", commands.handle(q, "C1", "keep slack-g6-1").text)
        assertEquals("slack-g6-1 is running, not asleep: use refresh", commands.handle(q, "C1", "recreate slack-g6-1").text)
        repo.save(repo.findById("slack-g6-1").get().copy(status = EnvStatus.SLEEPING_DESTROYED))
        assertEquals("Recreating *slack-g6-1* from its recipe with the newest images", commands.handle(q, "C1", "recreate slack-g6-1 --latest").text)
    }
}
