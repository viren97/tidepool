package dev.tidepool.server.slack

import dev.tidepool.core.command.Command
import dev.tidepool.core.command.CommandParser
import dev.tidepool.core.command.ParseResult
import dev.tidepool.server.envs.EnvRequestException
import org.slf4j.LoggerFactory

/**
 * `/tide …` (MVP.md §8): parses the text, runs the command for the caller and returns the reply. Slack-free,
 * so it is tested directly; [SlackBot] only moves text in and replies out.
 */
class TideCommands {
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
        else -> SlackMessage("`${command::class.simpleName!!.lowercase()}` isn't available in Slack yet. Use the web UI for now.")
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
