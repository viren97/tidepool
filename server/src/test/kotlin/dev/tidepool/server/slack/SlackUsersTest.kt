package dev.tidepool.server.slack

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SlackUsersTest {
    @Test
    fun `slack users map to handles by email and respect allowed domains`() {
        val api = object : SlackApi {
            override fun user(id: String) = when (id) {
                "U1" -> SlackUser(id, "Asha.K@acme.com", java.time.ZoneId.of("Asia/Kolkata"))
                "U2" -> SlackUser(id, "eve@evil.io", null)
                else -> SlackUser(id, null, null)
            }
            override fun userIdByEmail(email: String) = null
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
