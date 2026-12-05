package dev.tidepool.core.command

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.tide.DataMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Duration

class CommandParserTest {

    private fun ok(text: String): Command =
        when (val r = CommandParser.parse(text)) {
            is ParseResult.Ok -> r.command
            is ParseResult.Error -> error("expected ok for '$text', got: ${r.message}")
        }

    private fun err(text: String): String =
        when (val r = CommandParser.parse(text)) {
            is ParseResult.Error -> r.message
            is ParseResult.Ok -> error("expected error for '$text', got ${r.command}")
        }

    @Test
    fun `every example in the command reference parses`() {
        CommandParser.help.forEach { ok(it.example.removePrefix("/tide ")) }
        assertEquals(
            listOf("help", "services", "images", "builds", "up", "ls", "status", "urls", "refresh", "extend", "down",
                "logs", "keep", "recreate", "schedule"),
            CommandParser.help.map { it.name },
        )
    }

    @Test
    fun `up with every option`() {
        assertEquals(
            Command.Up(
                services = listOf(RequestedService("orders-api", "pr-42"), RequestedService("web")),
                name = "orders-pr-42",
                ttl = Duration.ofHours(48),
                data = DataMode.EMPTY,
                build = true,
                wait = true,
                schedule = "us-east",
                recreateMorning = true,
            ),
            ok("up orders-api:pr-42 --name orders-pr-42 web --ttl=48h --data empty --build --wait --schedule us-east --recreate-morning"),
        )
    }

    @Test
    fun `slack dashes count as double hyphens`() {
        assertEquals(Command.Up(listOf(RequestedService("web")), name = "smoke-1"), ok("up web —name smoke-1"))
    }

    @Test
    fun `empty text and help`() {
        assertEquals(Command.Help(), ok(""))
        assertEquals(Command.Help("up"), ok("help up"))
        assertEquals("Unknown command \"upp\". Did you mean \"up\"?", err("help upp"))
    }

    @Test
    fun `simple commands`() {
        assertEquals(Command.Services, ok("services"))
        assertEquals(Command.Images("orders-api", 10), ok("images orders-api"))
        assertEquals(Command.Images("orders-api", 5), ok("images orders-api --limit 5"))
        assertEquals(Command.Builds("orders-api", "pr-42"), ok("builds orders-api --ref pr-42"))
        assertEquals(Command.Ls(Command.Ls.Scope.ALL), ok("ls"))
        assertEquals(Command.Ls(Command.Ls.Scope.MINE), ok("LS --mine"))
        assertEquals(Command.Status("orders-pr-42"), ok("  status   orders-pr-42 "))
        assertEquals(Command.Urls("orders-pr-42"), ok("urls orders-pr-42"))
        assertEquals(Command.Extend("orders-pr-42", Duration.ofDays(2)), ok("extend orders-pr-42 2d"))
        assertEquals(Command.Down("orders-pr-42"), ok("down orders-pr-42"))
        assertEquals(Command.Logs("orders-pr-42", "orders-api"), ok("logs orders-pr-42 orders-api"))
        assertEquals(Command.Keep("orders-pr-42"), ok("keep orders-pr-42 --tonight"))
        assertEquals(Command.Recreate("orders-pr-42", latest = true), ok("recreate orders-pr-42 --latest"))
    }

    @Test
    fun `refresh with and without tags`() {
        assertEquals(Command.Refresh("orders-pr-42"), ok("refresh orders-pr-42"))
        assertEquals(
            Command.Refresh("orders-pr-42", listOf(RequestedService("orders-api", "pr-43")), resetData = true, build = true),
            ok("refresh orders-pr-42 orders-api:pr-43 --reset-data --build"),
        )
    }

    @Test
    fun `schedule forms`() {
        assertEquals(Command.Schedule(), ok("schedule"))
        assertEquals(Command.Schedule("orders-pr-42"), ok("schedule orders-pr-42"))
        assertEquals(
            Command.Schedule("orders-pr-42", set = "us-east", recreateMorning = false),
            ok("schedule orders-pr-42 --set us-east --recreate-morning off"),
        )
        assertEquals("--recreate-morning must be on or off", err("schedule orders-pr-42 --recreate-morning maybe"))
        assertEquals("Name the env to change: /tide schedule <ns> …", err("schedule --set us-east"))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "upp web                       | Unknown command \"upp\". Did you mean \"up\"?",
            "stauts orders-pr-42           | Unknown command \"stauts\". Did you mean \"status\"?",
            "deploy web                    | Unknown command \"deploy\". Try /tide help",
            "up web --nmae x-1             | Unknown option \"--nmae\" for up. Did you mean \"--name\"? Usage: {up}",
            "up                            | Usage: {up}",
            "up web --name Orders_PR42     | \"Orders_PR42\" isn't a valid namespace: use lowercase letters, digits and '-', 3–30 chars, starting with a letter",
            "up web --name                 | --name needs a value. Usage: {up}",
            "up web --ttl 1w               | --ttl \"1w\" isn't a duration: use minutes, hours or days like 30m, 24h, 7d",
            "up web --data snapshot        | --data must be empty or seed",
            "up web --build=yes            | --build takes no value",
            "up Web:main                   | \"Web\" isn't a service name. See /tide services",
            "up web:                       | \"\" isn't a valid image tag",
            "status                        | Usage: /tide status <ns>",
            "status a b                    | Usage: /tide status <ns>",
            "keep orders-pr-42             | keep needs --tonight: /tide keep orders-pr-42 --tonight",
            "ls --mine --all               | Use either --mine or --all, not both",
            "images web --limit 0          | --limit must be a number from 1 to 100",
            "extend orders-pr-42 soon      | duration \"soon\" isn't a duration: use minutes, hours or days like 30m, 24h, 7d",
        ],
    )
    fun `errors are specific`(input: String, expected: String) {
        // "{up}" stands for up's usage line, which holds the CSV delimiter.
        val upUsage = "/tide " + CommandParser.help.single { it.name == "up" }.usage
        assertEquals(expected.replace("{up}", upUsage), err(input))
    }

    @Test
    fun `suggestions catch swapped characters in env names`() {
        assertEquals("orders-pr-42", Suggestions.closest("orders-pr-24", listOf("orders-pr-42", "asha-web-main")))
        assertEquals(null, Suggestions.closest("billing", listOf("orders-pr-42", "asha-web-main")))
        assertEquals(1, Suggestions.distance("ab", "ba"))
    }
}
