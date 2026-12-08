package dev.tidepool.server.slack

import com.slack.api.model.block.ActionsBlock
import com.slack.api.model.block.SectionBlock
import com.slack.api.model.block.composition.MarkdownTextObject
import com.slack.api.model.block.element.ButtonElement
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.EnvView
import dev.tidepool.server.envs.JobView
import dev.tidepool.server.envs.StepView
import dev.tidepool.server.schedule.ScheduleProperties
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.web.CreateEnvPageIT
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * Renders what the bot sends, without Slack: real commands, thread messages and `#tidepool-status` lines from the
 * Slack code, recorded by a fake [SlackApi] and written as `build/slack-preview/index.html` (docs/test-results.md).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["tidepool.jobs.enabled=false", "tidepool.github.services=acme/web,acme/orders-api"],
)
@Import(PostgresTestConfig::class, CreateEnvPageIT.Fakes::class)
@Tag("integration")
class SlackPreviewIT @Autowired constructor(
    private val envs: EnvService,
    private val repo: EnvRepository,
    private val jobs: JobRepository,
    private val events: EventRepository,
    private val state: EnvState,
    private val catalog: ServiceCatalog,
    private val scheduleProps: ScheduleProperties,
) {
    /** Keeps whole messages (text and blocks), where [FakeSlack] keeps only what the assertions need. */
    private class Recording : SlackApi {
        val sent = mutableListOf<Pair<String, SlackMessage>>()
        override fun user(id: String) = SlackUser(id, "$id@acme.com", null)
        override fun userIdByEmail(email: String) = "U-" + email.substringBefore('@')
        override fun post(channel: String, message: SlackMessage, threadTs: String?): String {
            sent += (if (threadTs == null) channel else "$channel · thread") to message
            return "1700000000.%06d".format(sent.size)
        }
        override fun update(channel: String, ts: String, message: SlackMessage) {
            sent += "$channel · message edited" to message
        }
    }

    private val slack = Recording()
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val actions by lazy { TideActions(envs, format) }
    private val commands by lazy { TideCommands(envs, slack, format, actions, catalog, scheduleProps.toSettings()) }
    private val orders = TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/orders-api.yaml")).readText())
    private val notifier by lazy {
        StatusNotifier(slack, "#tidepool-status", repo, jobs, events, state, TideFileSource { name, _ -> if (name == "orders-api") orders else null },
            scheduleProps.toSettings(), format, { it.run() })
    }

    private val sections = mutableListOf<Pair<String, List<Pair<String, SlackMessage>>>>()

    private fun section(title: String, block: () -> Unit) {
        val from = slack.sent.size
        block()
        sections += title to slack.sent.drop(from).toList()
    }

    private fun reply(channel: String, text: String) {
        val m = commands.handle(SlackCaller("U-asha", "asha", "asha@acme.com", null), channel, text)
        slack.sent += "$channel · /tide $text${if (m.inChannel) "" else " (only you)"}" to m
    }

    private fun view(status: EnvStatus, detail: String? = null, failed: String? = null): EnvView {
        val now = Instant.now()
        val services = if (status == EnvStatus.READY || failed != null) listOf(
            ServiceImage("orders-api", "pr-42", "sha256:77aa001c9e4f2b3d"),
            ServiceImage("payments-api", "main", "sha256:9f8e7d6c5b4a3210"),
            ServiceImage("web", "main", "sha256:1a2b3c4d5e6f7a8b"),
        ) else emptyList()
        val urls = if (status == EnvStatus.READY) listOf("https://web-orders-pr-42.tide.acme.dev", "https://orders-api-orders-pr-42.tide.acme.dev") else emptyList()
        val job = failed?.let { JobView(7, JobKind.CREATE, "FAILED", it, listOf(StepView("deploy", "FAILED", null, it))) }
        return EnvView("orders-pr-42", "asha", status, detail, "office-ist", false, null, now + Duration.ofHours(23).plusMinutes(52),
            now - Duration.ofMinutes(8), services, urls, job)
    }

    private fun publish(type: String, message: String) =
        notifier.on(EnvEventPublished(EventRecord(id = 1, namespace = "orders-pr-42", type = type, message = message)))

    @Test
    fun `writes the preview of every kind of bot message`() {
        section("Commands") {
            reply("#team-orders", "help")
            reply("#team-orders", "up orders-api:pr-42 web --name orders-pr-42")
            reply("#team-orders", "ls")
            reply("#team-orders", "services")
            reply("#team-orders", "images orders-api")
            reply("#team-orders", "builds orders-api")
            reply("#team-orders", "down orders-pr-42")
            reply("#team-orders", "schedule")
        }
        section("The requester's thread message, edited in place") {
            slack.update("#team-orders", "1", actions.threadMessage(view(EnvStatus.WAITING_FOR_BUILD,
                "orders-api:pr-42 build: job docker, step 4/7 \"Push to ECR\" (3m12s) · https://github.com/acme/orders-api/actions/runs/8")))
            slack.update("#team-orders", "1", actions.threadMessage(view(EnvStatus.READY)))
            slack.update("#team-orders", "1", actions.threadMessage(view(EnvStatus.FAILED, failed = "orders-api readiness timeout: 0/1 pods ready after 5m")))
            slack.post("#team-orders", actions.warningMessage("<@U-asha> orders-pr-42 will be destroyed at 20:00 IST (off-hours)", "orders-pr-42"), "1")
        }
        section("#tidepool-status") {
            publish("created", "orders-pr-42 requested by @asha: orders-api:pr-42, web")
            publish("waiting_for_build", "orders-pr-42 waiting for orders-api build · https://github.com/acme/orders-api/actions/runs/8")
            publish("ready", "orders-pr-42 ready in 6m05s")
            publish("refreshed", "orders-pr-42 orders-api → sha-77aa001")
            publish("expiring", "orders-pr-42 expires in 1h")
            publish("deleted", "orders-pr-42 deleted by @asha")
        }

        val out = File("build/slack-preview/index.html")
        out.parentFile.mkdirs()
        out.writeText(SlackPreview.html(sections))
        assertTrue(sections.all { it.second.isNotEmpty() }, "every section has messages")
    }
}

/** Slack's mrkdwn and the two block kinds Tidepool sends (section, buttons) as plain HTML. Close enough to read, not a copy of Slack. */
object SlackPreview {
    fun html(sections: List<Pair<String, List<Pair<String, SlackMessage>>>>) = buildString {
        append("<!doctype html><meta charset=utf-8><title>Tidepool bot messages</title><style>")
        append("body{font:15px/1.45 -apple-system,Segoe UI,sans-serif;margin:24px auto;max-width:860px;color:#1d1c1d;background:#fff}")
        append("h1{font-size:20px}h2{font-size:15px;margin:28px 0 8px;color:#616061;text-transform:uppercase;letter-spacing:.04em}")
        append(".m{display:flex;gap:10px;padding:10px 12px;border-radius:6px}.m:hover{background:#f8f8f8}")
        append(".av{width:36px;height:36px;border-radius:6px;background:#0b6e99;color:#fff;font-weight:700;display:flex;align-items:center;justify-content:center;flex:none}")
        append(".who b{margin-right:6px}.app{font-size:10px;background:#e8e8e8;border-radius:3px;padding:1px 4px;color:#616061;margin-right:6px}.ch{font-size:12px;color:#616061}")
        append(".t{white-space:pre-wrap}code{font:12px Menlo,monospace;background:#f6f6f6;border:1px solid #e0e0e0;border-radius:3px;padding:1px 3px;color:#c01343}")
        append("a{color:#1264a3;text-decoration:none}.men{background:#e8f5fa;color:#1264a3;border-radius:3px;padding:0 2px}")
        append(".btns{margin-top:8px;display:flex;gap:8px;flex-wrap:wrap}.b{border:1px solid #bbb;border-radius:4px;padding:3px 12px;font-weight:600;font-size:13px;background:#fff}")
        append(".primary{background:#007a5a;border-color:#007a5a;color:#fff}.danger{color:#e01e5a;border-color:#e01e5a}")
        append("p.note{color:#616061;font-size:13px}</style>")
        append("<h1>Tidepool bot messages</h1><p class=note>Rendered from the bot's own code by <code>SlackPreviewIT</code> with a fake Slack API ")
        append("(no workspace needed). Text and buttons are exactly what would be sent; the look only approximates Slack.</p>")
        for ((title, messages) in sections) {
            append("<h2>").append(esc(title)).append("</h2>")
            for ((where, m) in messages) {
                append("<div class=m><div class=av>T</div><div><div class=who><b>Tidepool</b><span class=app>APP</span><span class=ch>")
                append(esc(where)).append("</span></div>")
                val section = m.blocks.filterIsInstance<SectionBlock>().firstOrNull()?.text as? MarkdownTextObject
                append("<div class=t>").append(mrkdwn(section?.text ?: m.text)).append("</div>")
                val buttons = m.blocks.filterIsInstance<ActionsBlock>().flatMap { it.elements }.filterIsInstance<ButtonElement>()
                if (buttons.isNotEmpty()) {
                    append("<div class=btns>")
                    buttons.forEach { append("<span class='b ${it.style ?: ""}'>").append(esc(it.text.text)).append("</span>") }
                    append("</div>")
                }
                append("</div></div>")
            }
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun mrkdwn(text: String): String = esc(text)
        .replace(Regex("&lt;@([\\w-]+)&gt;")) { "<span class=men>@${it.groupValues[1].removePrefix("U-")}</span>" }
        .replace(Regex("&lt;(https?://[^|&]+)\\|([^&]+)&gt;")) { "<a href='${it.groupValues[1]}'>${it.groupValues[2]}</a>" }
        .replace(Regex("&lt;(https?://[^&]+)&gt;")) { "<a href='${it.groupValues[1]}'>${it.groupValues[1]}</a>" }
        .replace(Regex("`([^`]+)`")) { "<code>${it.groupValues[1]}</code>" }
        .replace(Regex("(^|\\s)\\*([^*\\n]+)\\*")) { "${it.groupValues[1]}<b>${it.groupValues[2]}</b>" }
}
