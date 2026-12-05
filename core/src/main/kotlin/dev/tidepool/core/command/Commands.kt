package dev.tidepool.core.command

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.tide.DataMode
import java.time.Duration

/** A parsed `/tide …` command (MVP.md §8). `ns` is always the env's namespace name. */
sealed interface Command {
    data class Help(val command: String? = null) : Command
    data object Services : Command
    data class Images(val service: String, val limit: Int = 10) : Command
    data class Builds(val service: String, val ref: String? = null) : Command
    data class Up(
        val services: List<RequestedService>,
        val name: String? = null,
        val ttl: Duration? = null,
        val data: DataMode? = null,
        val build: Boolean = false,
        val wait: Boolean = false,
        val schedule: String? = null,
        val recreateMorning: Boolean = false,
    ) : Command
    data class Ls(val scope: Scope = Scope.ALL) : Command {
        enum class Scope { MINE, ALL }
    }
    data class Status(val ns: String) : Command
    data class Urls(val ns: String) : Command
    data class Refresh(
        val ns: String,
        val services: List<RequestedService> = emptyList(),
        val resetData: Boolean = false,
        val build: Boolean = false,
    ) : Command
    data class Extend(val ns: String, val by: Duration) : Command
    data class Down(val ns: String) : Command
    data class Logs(val ns: String, val service: String) : Command
    data class Keep(val ns: String) : Command
    data class Recreate(val ns: String, val latest: Boolean = false) : Command
    data class Schedule(val ns: String? = null, val set: String? = null, val recreateMorning: Boolean? = null) : Command
}

sealed interface ParseResult {
    data class Ok(val command: Command) : ParseResult
    /** [message] is ready to show to the user. */
    data class Error(val message: String) : ParseResult
}

/** One line of `/tide help`: the command's usage and what it does. */
data class CommandHelp(val name: String, val usage: String, val summary: String, val example: String)
