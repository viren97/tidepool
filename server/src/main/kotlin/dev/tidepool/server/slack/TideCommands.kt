package dev.tidepool.server.slack

import dev.tidepool.core.command.Command
import dev.tidepool.core.command.CommandParser
import dev.tidepool.core.command.ParseResult
import dev.tidepool.core.schedule.OffHours
import dev.tidepool.core.schedule.ScheduleSettings
import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.RefreshEnvRequest
import dev.tidepool.server.envs.ServiceRef
import org.slf4j.LoggerFactory

/**
 * `/tide …` (MVP.md §8): parses the text, runs the command for the caller and returns the reply. Slack-free,
 * so it is tested directly; [SlackBot] only moves text in and replies out.
 */
class TideCommands(
    private val envs: EnvService,
    private val slack: SlackApi,
    private val format: SlackFormat,
    private val actions: TideActions,
    private val catalog: ServiceCatalog,
    private val schedules: ScheduleSettings,
) {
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
        is Command.Refresh -> {
            envs.refresh(caller.handle, command.ns, RefreshEnvRequest(command.services.map { ServiceRef(it.name, it.tag) }, command.resetData, command.build))
            val what = if (command.services.isEmpty()) "the latest images" else command.services.joinToString(", ") { it.name + (it.tag?.let { t -> ":$t" } ?: "") }
            SlackMessage("Refreshing *${command.ns}* with $what${if (command.resetData) ", data reset" else ""}")
        }
        is Command.Extend -> {
            envs.extend(caller.handle, command.ns, "${command.by.toMinutes()}m")
            SlackMessage("Extending *${command.ns}* by ${short(command.by)}")
        }
        is Command.Down -> {
            envs.get(command.ns) // unknown env → its message now, not after the click
            actions.downConfirm(command.ns)
        }
        is Command.Logs -> {
            envs.get(command.ns)
            SlackMessage("<${format.envUrl(command.ns)}/logs/${command.service}|${command.service} logs in ${command.ns}>\n" +
                "`kubectl -n ${command.ns} logs deploy/${command.service} -f`")
        }
        is Command.Services -> SlackMessage(catalog.services().joinToString("\n") { s ->
            "*${s.name}* (${s.repo})" + (s.problem?.let { " ⚠️ $it" } ?: (if (s.requires.isEmpty()) "" else " needs ${s.requires.joinToString(", ")}"))
        }.ifEmpty { "No services configured (tidepool.github.services)" })
        is Command.Images -> SlackMessage(catalog.images(command.service, command.limit).joinToString("\n") { i ->
            "`${i.tag}` ${i.digest.removePrefix("sha256:").take(12)}" + (i.pushedAt?.let { " · pushed ${format.ago(it)}" } ?: "") +
                (i.buildUrl?.let { " · <$it|build>" } ?: "")
        }.ifEmpty { "No images for ${command.service} yet" })
        is Command.Builds -> SlackMessage(catalog.builds(command.service, command.ref).joinToString("\n") { b ->
            val icon = when { b.status != "completed" -> "🔨"; b.conclusion == "success" -> "✅"; else -> "❌" }
            "$icon `${b.tag ?: b.sha.take(7)}` ${if (b.status == "completed") b.conclusion else b.status} · ${format.ago(b.createdAt)} · <${b.url}|run ${b.id}>"
        }.ifEmpty { "No builds of ${command.service}" + (command.ref?.let { " for $it" } ?: "") })
        is Command.Schedule -> schedule(caller, command)
        is Command.Keep -> SlackMessage(envs.keepTonight(caller.handle, command.ns).message)
        is Command.Recreate -> {
            envs.recreate(caller.handle, command.ns, command.latest)
            SlackMessage("Recreating *${command.ns}* from its recipe${if (command.latest) " with the newest images" else ""}")
        }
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
            envs.linkSlack(queued.namespace, channel, ts, caller.email, caller.zone)
            SlackMessage("Creating *${queued.namespace}*: follow it in the channel or at ${format.envUrl(queued.namespace)}")
        } catch (e: Exception) {
            log.info("Couldn't post {} to {}: {}", queued.namespace, channel, e.message)
            SlackMessage(format.thread(env) + "\n_(Invite @tidepool to this channel for live updates.)_")
        }
    }

    private fun schedule(caller: SlackCaller, command: Command.Schedule): SlackMessage {
        val ns = command.ns ?: return SlackMessage(schedules.definitions.values.sortedBy { it.name }.joinToString("\n") { s ->
            val default = if (s.name == schedules.default) " (default)" else ""
            if (s.offHours == OffHours.NONE) "`${s.name}`$default never destroyed at night"
            else "`${s.name}`$default ${s.timezone?.id ?: "your Slack timezone"}, ${s.days.sorted().joinToString(",") { it.name.take(3) }} " +
                "${s.start}–${s.end}; destroyed outside those hours"
        })
        val s = if (command.set != null || command.recreateMorning != null) envs.setSchedule(caller.handle, ns, command.set, command.recreateMorning)
        else envs.schedule(ns)
        val at = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM HH:mm z").withZone(s.zone)
        return SlackMessage(buildString {
            append("*$ns* is on `${s.schedule}`")
            append(s.plan.destroyAt?.let { "; next destroyed ${at.format(it)}" } ?: "; not destroyed by the schedule before its TTL")
            s.plan.recreateAt?.let { append(", recreated ${at.format(it)}") }
            append(". Recreate in the morning: ${if (s.recreateMorning) "on" else "off"}")
            s.keepUntil?.let { append(". Kept until ${at.format(it)}") }
        })
    }

    /** `7d`, `24h`, `90m`, as typed. */
    private fun short(d: java.time.Duration) = when {
        d.toMinutes() % (24 * 60) == 0L && d.toDays() > 1 -> "${d.toDays()}d"
        d.toMinutes() % 60 == 0L -> "${d.toHours()}h"
        else -> "${d.toMinutes()}m"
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
