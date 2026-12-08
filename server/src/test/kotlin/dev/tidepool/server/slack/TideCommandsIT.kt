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
    private val slack = FakeSlack(failPostsTo = setOf("GPRIVATE"))
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val commands = TideCommands(envs, slack, format, TideActions(envs, format))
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
}
