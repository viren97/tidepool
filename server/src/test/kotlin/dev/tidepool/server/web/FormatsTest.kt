package dev.tidepool.server.web

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class FormatsTest {
    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val fmt = Formats(Clock.fixed(now, ZoneOffset.UTC))

    @Test
    fun `time left`() {
        assertEquals("2d 4h", fmt.left(now + Duration.ofHours(52)))
        assertEquals("23h 10m", fmt.left(now + Duration.ofMinutes(23 * 60 + 10)))
        assertEquals("12m", fmt.left(now + Duration.ofMinutes(12)))
        assertEquals("expired", fmt.left(now - Duration.ofMinutes(1)))
        assertEquals("3h ago", fmt.ago(now - Duration.ofHours(3)))
        assertEquals("8 Dec 10:00 UTC", fmt.time(now))
    }

    @Test
    fun `parts mark URLs so templates can link them`() {
        val parts = fmt.parts("orders-api:pr-42 build 3/5 · https://github.com/acme/orders-api/actions/runs/8")
        assertEquals("orders-api:pr-42 build 3/5 · https://github.com/acme/orders-api/actions/runs/8", parts.joinToString("") { it.text })
        assertEquals(listOf("https://github.com/acme/orders-api/actions/runs/8"), parts.filter { it.link }.map { it.text })
        assertEquals(emptyList<TextPart>(), fmt.parts(null).filter { it.link })
    }
}
