package dev.tidepool.server.envs

import dev.tidepool.server.store.EventRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.io.IOException
import java.time.Instant

class EnvEventBusTest {
    /** Keeps what would go over the wire: the event views, in order. */
    private class RecordingEmitter(private val failing: Boolean = false) : SseEmitter() {
        val sent = mutableListOf<EnvEventView>()
        override fun send(builder: SseEventBuilder) {
            if (failing) throw IOException("client went away")
            sent += builder.build().mapNotNull { it.data as? EnvEventView }
        }
    }

    private val stored = mutableListOf<EventRecord>()
    private fun store(ns: String, type: String) = EventRecord(id = stored.size + 1L, namespace = ns, type = type, message = "$ns $type", createdAt = Instant.EPOCH)
        .also { stored += it }

    private val history = EventHistory { ns, after -> stored.filter { it.namespace == ns && it.id!! > (after ?: 0) } }
    private val emitters = mutableListOf<RecordingEmitter>()
    private var nextFails = false
    private val bus = EnvEventBus(history) { RecordingEmitter(nextFails).also { emitters += it } }

    @Test
    fun `replays the past, then pushes new events of that env only`() {
        store("orders-pr-42", "created")
        store("web-main", "created")
        bus.subscribe("orders-pr-42", null)
        bus.on(EnvEventPublished(store("orders-pr-42", "ready")))
        bus.on(EnvEventPublished(store("web-main", "ready")))

        assertEquals(listOf("created", "ready"), emitters.single().sent.map { it.type })
        assertEquals(listOf(1L, 3L), emitters.single().sent.map { it.id })
    }

    @Test
    fun `resumes after Last-Event-ID and never sends an event twice`() {
        store("orders-pr-42", "created")
        store("orders-pr-42", "waiting_for_build")
        val ready = store("orders-pr-42", "ready")
        bus.subscribe("orders-pr-42", 1)
        bus.on(EnvEventPublished(ready)) // committed while the replay ran: already sent

        assertEquals(listOf(2L, 3L), emitters.single().sent.map { it.id })
    }

    @Test
    fun `a client that went away is dropped`() {
        nextFails = true
        bus.subscribe("orders-pr-42", null)
        assertEquals(1, bus.subscriberCount("orders-pr-42"))
        bus.on(EnvEventPublished(store("orders-pr-42", "ready")))
        assertEquals(0, bus.subscriberCount("orders-pr-42"))
    }
}
