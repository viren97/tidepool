package dev.tidepool.server.slack

import dev.tidepool.core.command.Command
import dev.tidepool.core.command.CommandParser
import dev.tidepool.core.command.ParseResult
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.ServiceRef
import org.slf4j.LoggerFactory

/**
 * `/tide …` (MVP.md §8): parses the text, runs the command for the caller and returns the reply. Slack-free,
 * so it is tested directly; [SlackBot] only moves text in and replies out.
 */
class TideCommands(private val envs: EnvService, private val slack: SlackApi, private val format: SlackFormat, private val actions: TideActions) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun handle(caller: SlackCaller, channel: String, text: String): SlackMessage =
        when (val parsed = CommandParser.parse(text)) {
            is ParseResult.Error -> SlackMessage(parsed.message)
            is ParseResult.Ok -> try {
                run(caller, channel, parsed.command)
            } catch (e: EnvRequestException) {
                SlackMessage(e.message ?: "Refused")
            } catch (e: Exception) {
                log.warn("/tide {} failed for {}", text, caller.handle, e)
                SlackMessage("Something went wrong running that: ${e.message}. Try again, or ask in #tidepool-status.")
            }
        }

    private fun run(caller: SlackCaller, channel: String, command: Command): SlackMessage = when (command) {
        is Command.Help -> help(command.command)
        is Command.Up -> up(caller, channel, command)
        is Command.Ls -> {
            val list = envs.list(if (command.scope == Command.Ls.Scope.MINE) caller.handle else null)
            SlackMessage(if (list.isEmpty()) "No envs. Create one with `/tide up <service>`" else list.joinToString("\n") { format.line(it) })
        }
        is Command.Status -> SlackMessage(format.thread(envs.get(command.ns)))
        is Command.Urls -> SlackMessage(format.urls(envs.get(command.ns)))
        else -> SlackMessage("`${command::class.simpleName!!.lowercase()}` isn't available in Slack yet. Use the web UI for now.")
    }

    /**
     * Queues the env, then posts the message that tracks it in the channel (G3 edits it in place). If the bot can't
     * post there (a private channel it isn't in), the status comes back to the user instead.
     */
    private fun up(caller: SlackCaller, channel: String, up: Command.Up): SlackMessage {
        val queued = envs.create(caller.handle, CreateEnvRequest(
            services = up.services.map { ServiceRef(it.name, it.tag) },
            name = up.name,
            ttl = up.ttl?.let { "${it.toMinutes()}m" },
            data = up.data?.name?.lowercase(),
            build = up.build,
            wait = up.wait,
            schedule = up.schedule,
            recreateMorning = up.recreateMorning,
        ))
        val env = envs.get(queued.namespace)
        return try {
            val ts = slack.post(channel, actions.threadMessage(env))
            envs.linkSlack(queued.namespace, channel, ts, caller.email)
            SlackMessage("Creating *${queued.namespace}*: follow it in the channel or at ${format.envUrl(queued.namespace)}")
        } catch (e: Exception) {
            log.info("Couldn't post {} to {}: {}", queued.namespace, channel, e.message)
            SlackMessage(format.thread(env) + "\n_(Invite @tidepool to this channel for live updates.)_")
        }
    }

    private fun help(name: String?): SlackMessage {
        if (name != null) {
            val h = CommandParser.help.first { it.name == name }
            return SlackMessage("*/tide ${h.usage}*\n${h.summary}\nExample: `${h.example}`")
        }
        val lines = CommandParser.help.joinToString("\n") { "`/tide ${it.usage}`\n      ${it.summary}" }
        return SlackMessage("*Tidepool commands*\n$lines\n`/tide help <cmd>` shows one with an example.")
    }
}
