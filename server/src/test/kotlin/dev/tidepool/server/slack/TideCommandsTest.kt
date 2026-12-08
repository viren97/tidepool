package dev.tidepool.server.slack

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TideCommandsTest {
    private val asha = SlackCaller("U1", "asha", "asha@acme.com", null)
    private val commands = TideCommands()

    @Test
    fun `help lists every command and explains one`() {
        val all = commands.handle(asha, "C1", "").text
        assertTrue(all.contains("/tide up <svc[:tag]>") && all.contains("/tide schedule"), all)
        assertEquals(all, commands.handle(asha, "C1", "help").text)
        val up = commands.handle(asha, "C1", "help up").text
        assertTrue(up.contains("Creates an env in a new namespace") && up.contains("Example: `/tide up orders-api:pr-42"), up)
    }

    @Test
    fun `parse errors come back as the parser's message`() {
        assertEquals("Unknown command \"upp\". Did you mean \"up\"?", commands.handle(asha, "C1", "upp web").text)
    }

    @Test
    fun `slack users map to handles by email and respect allowed domains`() {
        val api = object : SlackApi {
            override fun user(id: String) = when (id) {
                "U1" -> SlackUser(id, "Asha.K@acme.com", java.time.ZoneId.of("Asia/Kolkata"))
                "U2" -> SlackUser(id, "eve@evil.io", null)
                else -> SlackUser(id, null, null)
            }
            override fun post(channel: String, message: SlackMessage, threadTs: String?) = "1"
            override fun update(channel: String, ts: String, message: SlackMessage) {}
        }
        val users = SlackUsers(api, listOf("acme.com"))
        assertEquals("asha-k", users.caller("U1").handle)
        assertEquals("Asia/Kolkata", users.caller("U1").zone?.id)
        assertTrue(assertThrows<SlackUserException> { users.caller("U2") }.message!!.contains("isn't allowed"))
        assertTrue(assertThrows<SlackUserException> { users.caller("U3") }.message!!.contains("users:read.email"))
    }
}
