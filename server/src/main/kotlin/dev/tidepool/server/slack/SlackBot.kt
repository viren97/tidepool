package dev.tidepool.server.slack

import com.slack.api.bolt.App
import com.slack.api.bolt.AppConfig
import com.slack.api.bolt.socket_mode.SocketModeApp
import com.slack.api.socket_mode.SocketModeClient
import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.TidepoolProperties
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.schedule.ScheduleProperties
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.server.web.AuthProperties
import dev.tidepool.server.web.Formats
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** `tidepool.slack` (MVP.md §6.4); the tokens come from the `tidepool/slack` secret. Without both tokens Slack is off. */
@ConfigurationProperties("tidepool.slack")
data class SlackProperties(
    val appToken: String = "",
    val botToken: String = "",
    val statusChannel: String = "#tidepool-status",
    /** Channel ids where `/tide` may be used; empty means anywhere. */
    val allowedChannels: List<String> = emptyList(),
    /** Where the UI is, for links; empty means `https://tidepool.<base-domain>`. */
    val uiUrl: String = "",
) {
    val enabled get() = appToken.isNotBlank() && botToken.isNotBlank()
}

/**
 * The Slack app in Socket Mode (backlog G1): no public endpoint, the server dials out to Slack. `/tide` is acked at
 * once (Slack allows 3 s) and answered through its response URL when the command has run.
 */
class SlackBot(
    private val props: SlackProperties,
    private val users: SlackUsers,
    private val commands: TideCommands,
    private val actions: TideActions,
    val app: App,
) :
    SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val workers: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private var socket: SocketModeApp? = null

    init {
        app.command("/tide") { req, ctx ->
            val p = req.payload
            if (props.allowedChannels.isNotEmpty() && p.channelId !in props.allowedChannels && p.channelName !in props.allowedChannels) {
                return@command ctx.ack("Tidepool isn't enabled in this channel. Use one of: ${props.allowedChannels.joinToString(", ")}")
            }
            workers.submit {
                val reply = try {
                    commands.handle(users.caller(p.userId), p.channelId, p.text.orEmpty())
                } catch (e: SlackUserException) {
                    SlackMessage(e.message!!)
                }
                ctx.respond { r -> r.responseType(if (reply.inChannel) "in_channel" else "ephemeral").text(reply.text).blocks(reply.blocks.ifEmpty { null }) }
            }
            ctx.ack()
        }
    }

    init {
        // Buttons: acked at once; the result goes only to the person who clicked (the thread message updates itself).
        for (id in TideActions.ALL) {
            app.blockAction(id) { req, ctx ->
                val p = req.payload
                val ns = p.actions.first().value
                workers.submit {
                    val text = try {
                        actions.handle(users.caller(p.user.id), id, ns)
                    } catch (e: SlackUserException) {
                        e.message!!
                    }
                    ctx.respond { r -> r.responseType("ephemeral").replaceOriginal(false).text(text) }
                }
                ctx.ack()
            }
        }
        app.blockAction(TideActions.OPEN) { _, ctx -> ctx.ack() } // a link button; Slack opens the URL
    }

    override fun start() {
        socket = SocketModeApp(props.appToken, SocketModeClient.Backend.JavaWebSocket, app).also { it.startAsync() }
        log.info("Slack bot connected in Socket Mode")
    }

    override fun stop() {
        socket?.stop()
        socket = null
        workers.shutdown()
    }

    override fun isRunning() = socket != null
}

/** Slack beans exist only with both tokens. */
private const val SLACK_ON = "!'\${tidepool.slack.app-token:}'.isBlank() && !'\${tidepool.slack.bot-token:}'.isBlank()"

@Configuration
@EnableConfigurationProperties(SlackProperties::class)
class SlackConfig(props: SlackProperties) {
    init {
        if (!props.enabled) LoggerFactory.getLogger(javaClass).warn("Slack is off: set tidepool.slack.app-token and bot-token (MVP.md §6.4) to turn on /tide")
    }

    /** Only with tokens: otherwise the server runs without Slack (the UI and API still work). */
    @Bean
    @ConditionalOnExpression(SLACK_ON)
    fun slackBot(
        props: SlackProperties, auth: AuthProperties, envs: EnvService, format: SlackFormat, catalog: ServiceCatalog, schedules: ScheduleProperties,
    ): SlackBot {
        val app = App(AppConfig.builder().singleTeamBotToken(props.botToken).build())
        val api = BoltSlackApi(app.client())
        val actions = TideActions(envs, format)
        return SlackBot(props, SlackUsers(api, auth.allowedEmailDomains), TideCommands(envs, api, format, actions, catalog, schedules.toSettings()), actions, app)
    }

    @Bean
    @ConditionalOnExpression(SLACK_ON)
    fun statusNotifier(
        bot: SlackBot, props: SlackProperties, repo: EnvRepository, jobs: JobRepository, events: EventRepository, state: EnvState,
        tideFiles: TideFileSource, schedules: ScheduleProperties, format: SlackFormat,
    ) = StatusNotifier(BoltSlackApi(bot.app.client()), props.statusChannel, repo, jobs, events, state, tideFiles, schedules.toSettings(), format,
        Executors.newVirtualThreadPerTaskExecutor())

    @Bean
    fun slackFormat(props: SlackProperties, fmt: Formats, tidepool: TidepoolProperties) =
        SlackFormat(fmt, props.uiUrl.ifBlank { "https://tidepool.${tidepool.baseDomain}" }.trimEnd('/'))

    @Bean
    @ConditionalOnExpression(SLACK_ON)
    fun slackThreads(bot: SlackBot, envs: EnvService, repo: EnvRepository, format: SlackFormat) =
        SlackThreads(envs, repo, BoltSlackApi(bot.app.client()), TideActions(envs, format), Executors.newVirtualThreadPerTaskExecutor())
}
