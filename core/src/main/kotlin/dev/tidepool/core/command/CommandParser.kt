package dev.tidepool.core.command

import dev.tidepool.core.env.NamespaceNames
import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.tide.DataMode
import dev.tidepool.core.tide.TideRules
import java.time.Duration

/**
 * The one grammar for `/tide` commands (MVP.md §8): `<command> <args…> [--flag [value]]…`.
 * Flags may come anywhere after the command, as `--flag value` or `--flag=value`. Pure, no I/O.
 */
object CommandParser {

    private class Spec(
        val usage: String,
        val summary: String,
        val example: String,
        /** Flags that take a value; every other allowed flag is a switch. */
        val valueFlags: Set<String> = emptySet(),
        val switches: Set<String> = emptySet(),
        val minArgs: Int = 0,
        val maxArgs: Int = minArgs,
        val build: Args.() -> Command,
    )

    private class Args(val command: String, val positional: List<String>, val flags: Map<String, String?>) {
        fun arg(i: Int): String = positional[i]
        fun argOrNull(i: Int): String? = positional.getOrNull(i)
        fun flag(name: String): String? = flags[name]
        fun has(name: String) = name in flags
    }

    private class Problem(message: String) : RuntimeException(message)

    private val specs: Map<String, Spec> = linkedMapOf(
        "help" to Spec("help [cmd]", "Lists commands, or the details of one", "/tide help up", maxArgs = 1) {
            Command.Help(argOrNull(0)?.also { if (it !in specs) throw unknownCommand(it) })
        },
        "services" to Spec("services", "Lists services and what each requires", "/tide services") { Command.Services },
        "images" to Spec("images <svc> [--limit 10]", "Lists the newest ECR tags with their build links",
            "/tide images orders-api", valueFlags = setOf("limit"), minArgs = 1) {
            Command.Images(service(arg(0)), flag("limit")?.let { limit(it) } ?: 10)
        },
        "builds" to Spec("builds <svc> [--ref pr-42]", "Shows recent GitHub runs with status",
            "/tide builds orders-api --ref pr-42", valueFlags = setOf("ref"), minArgs = 1) {
            Command.Builds(service(arg(0)), flag("ref")?.let { tag(it, "--ref") })
        },
        "up" to Spec(
            "up <svc[:tag]>… [--name <ns>] [--ttl D] [--data empty|seed] [--build] [--wait] [--schedule S] [--recreate-morning]",
            "Creates an env in a new namespace", "/tide up orders-api:pr-42 web --name orders-pr-42 --recreate-morning",
            valueFlags = setOf("name", "ttl", "data", "schedule"), switches = setOf("build", "wait", "recreate-morning"),
            minArgs = 1, maxArgs = Int.MAX_VALUE,
        ) {
            Command.Up(
                services = positional.map(::serviceTag),
                name = flag("name")?.let(::namespace),
                ttl = flag("ttl")?.let { duration(it, "--ttl") },
                data = flag("data")?.let(::dataMode),
                build = has("build"),
                wait = has("wait"),
                schedule = flag("schedule"),
                recreateMorning = has("recreate-morning"),
            )
        },
        "ls" to Spec("ls [--mine|--all]", "Lists envs: namespace, owner, status, age, TTL left", "/tide ls",
            switches = setOf("mine", "all")) {
            if (has("mine") && has("all")) throw Problem("Use either --mine or --all, not both")
            Command.Ls(if (has("mine")) Command.Ls.Scope.MINE else Command.Ls.Scope.ALL)
        },
        "status" to Spec("status <ns>", "Shows state, current step, build progress, health, URLs",
            "/tide status orders-pr-42", minArgs = 1) { Command.Status(arg(0)) },
        "urls" to Spec("urls <ns>", "Shows just the URLs", "/tide urls orders-pr-42", minArgs = 1) { Command.Urls(arg(0)) },
        "refresh" to Spec("refresh <ns> [svc:tag…] [--reset-data] [--build]",
            "Redeploys with new tags. No tags given means the latest image for each service's current ref.",
            "/tide refresh orders-pr-42", switches = setOf("reset-data", "build"), minArgs = 1, maxArgs = Int.MAX_VALUE) {
            Command.Refresh(arg(0), positional.drop(1).map(::serviceTag), has("reset-data"), has("build"))
        },
        "extend" to Spec("extend <ns> <dur>", "Pushes the TTL out (capped at maxTtl)", "/tide extend orders-pr-42 24h",
            minArgs = 2) { Command.Extend(arg(0), duration(arg(1), "duration")) },
        "down" to Spec("down <ns>", "Deletes the env and its namespace (owner or admin, with confirmation)",
            "/tide down orders-pr-42", minArgs = 1) { Command.Down(arg(0)) },
        "logs" to Spec("logs <ns> <svc>", "Links to the UI log view, and shows the kubectl logs command",
            "/tide logs orders-pr-42 orders-api", minArgs = 2) { Command.Logs(arg(0), service(arg(1))) },
        "keep" to Spec("keep <ns> --tonight", "Skips tonight's off-hours destroy", "/tide keep orders-pr-42 --tonight",
            switches = setOf("tonight"), minArgs = 1) {
            if (!has("tonight")) throw Problem("keep needs --tonight: /tide keep ${arg(0)} --tonight")
            Command.Keep(arg(0))
        },
        "recreate" to Spec("recreate <ns> [--latest]",
            "Rebuilds a schedule-destroyed env from its recipe. --latest uses the newest images.",
            "/tide recreate orders-pr-42", switches = setOf("latest"), minArgs = 1) { Command.Recreate(arg(0), has("latest")) },
        "schedule" to Spec("schedule [<ns>] [--set S] [--recreate-morning on|off]",
            "Shows the schedules, or shows/changes one env's schedule", "/tide schedule orders-pr-42 --recreate-morning on",
            valueFlags = setOf("set", "recreate-morning"), maxArgs = 1) {
            if (argOrNull(0) == null && flags.isNotEmpty()) throw Problem("Name the env to change: /tide schedule <ns> …")
            Command.Schedule(argOrNull(0), flag("set"), flag("recreate-morning")?.let(::onOff))
        },
    )

    /** Every command, in the order `/tide help` lists them. */
    val help: List<CommandHelp> = specs.map { (name, s) -> CommandHelp(name, s.usage, s.summary, s.example) }

    val commandNames: Set<String> get() = specs.keys

    /** Parses the text after `/tide`. Empty text is `help`. Slack turns `--` into a dash, so a dash counts as `--`. */
    fun parse(text: String): ParseResult {
        val tokens = text.replace("\u2014", "--").replace("\u2013", "--").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return ParseResult.Ok(Command.Help())
        val name = tokens[0].lowercase()
        val spec = specs[name] ?: return ParseResult.Error(unknownCommand(name).message!!)
        return try {
            ParseResult.Ok(spec.build(split(name, spec, tokens.drop(1))))
        } catch (e: Problem) {
            ParseResult.Error(e.message!!)
        }
    }

    private fun split(command: String, spec: Spec, tokens: List<String>): Args {
        val positional = mutableListOf<String>()
        val flags = linkedMapOf<String, String?>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i++]
            if (!token.startsWith("--")) { positional += token; continue }
            val (flag, inline) = token.removePrefix("--").let { it.substringBefore('=') to it.substringAfter('=', "").ifEmpty { null } }
            when (flag) {
                in spec.switches -> if (inline != null) throw Problem("--$flag takes no value") else flags[flag] = null
                in spec.valueFlags -> flags[flag] = inline ?: tokens.getOrNull(i)?.takeUnless { it.startsWith("--") }?.also { i++ }
                    ?: throw Problem("--$flag needs a value. Usage: /tide ${spec.usage}")
                else -> {
                    val guess = Suggestions.closest(flag, spec.switches + spec.valueFlags)
                    throw Problem("Unknown option \"--$flag\" for $command." + (guess?.let { " Did you mean \"--$it\"?" } ?: "") +
                        " Usage: /tide ${spec.usage}")
                }
            }
        }
        if (positional.size < spec.minArgs || positional.size > spec.maxArgs) {
            throw Problem("Usage: /tide ${spec.usage}")
        }
        return Args(command, positional, flags)
    }

    private fun unknownCommand(name: String): Problem {
        val guess = Suggestions.closest(name, specs.keys)
        return Problem("Unknown command \"$name\"." + (guess?.let { " Did you mean \"$it\"?" } ?: " Try /tide help"))
    }

    private val serviceName = Regex(TideRules.DNS_LABEL)
    private val imageTag = Regex(TideRules.IMAGE_TAG)
    private val durationFormat = Regex("([1-9][0-9]*)([mhd])")

    private fun service(s: String): String =
        s.takeIf { serviceName.matches(it) && it.length <= TideRules.SERVICE_NAME_MAX }
            ?: throw Problem("\"$s\" isn't a service name. See /tide services")

    private fun tag(s: String, what: String): String =
        s.takeIf { imageTag.matches(it) } ?: throw Problem("\"$s\" isn't a valid $what tag")

    private fun serviceTag(s: String): RequestedService {
        val name = service(s.substringBefore(':'))
        return RequestedService(name, if (':' in s) tag(s.substringAfter(':'), "image") else null)
    }

    private fun namespace(s: String): String = NamespaceNames.check(s)?.let { throw Problem(it.message) } ?: s

    /** A duration like `30m`, `24h` or `7d` (the `--ttl` and `extend` format), or null. Used by the REST API too. */
    fun parseDuration(s: String): Duration? = try { duration(s, "") } catch (e: Problem) { null }

    private fun duration(s: String, what: String): Duration {
        val m = durationFormat.matchEntire(s) ?: throw Problem("$what \"$s\" isn't a duration: use minutes, hours or days like 30m, 24h, 7d")
        val n = m.groupValues[1].toLong()
        return when (m.groupValues[2]) { "m" -> Duration.ofMinutes(n); "h" -> Duration.ofHours(n); else -> Duration.ofDays(n) }
    }

    private fun dataMode(s: String): DataMode = when (s.lowercase()) {
        "empty" -> DataMode.EMPTY
        "seed" -> DataMode.SEED
        else -> throw Problem("--data must be empty or seed")
    }

    private fun limit(s: String): Int = s.toIntOrNull()?.takeIf { it in 1..100 } ?: throw Problem("--limit must be a number from 1 to 100")

    private fun onOff(s: String): Boolean = when (s.lowercase()) {
        "on" -> true
        "off" -> false
        else -> throw Problem("--recreate-morning must be on or off")
    }
}
