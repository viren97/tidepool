package dev.tidepool.server.envs

import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.EventRepository
import org.springframework.http.MediaType
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Published (as a Spring application event) for every env event once it's stored. In-process listeners
 * (the SSE bus here, the Slack thread updater and status notifier later) subscribe with `@EventListener`.
 */
data class EnvEventPublished(val event: EventRecord)

/** The JSON each SSE message carries (MVP.md §7 event types in [type]). */
data class EnvEventView(val id: Long, val namespace: String, val type: String, val message: String, val actor: String?, val createdAt: Instant) {
    constructor(e: EventRecord) : this(e.id!!, e.namespace, e.type, e.message, e.actor, e.createdAt)
}

/** Past events of an env, for replay when a client (re)connects. */
fun interface EventHistory {
    /** After [afterId] in order; with null, the last few, oldest first. */
    fun events(namespace: String, afterId: Long?): List<EventRecord>
}

class EventRepositoryHistory(private val events: EventRepository) : EventHistory {
    override fun events(namespace: String, afterId: Long?) =
        if (afterId != null) events.findByNamespaceAndIdGreaterThanOrderById(namespace, afterId)
        else events.findTop50ByNamespaceOrderByIdDesc(namespace).reversed()
}

/**
 * `GET /api/v1/envs/{ns}/events` (MVP.md §8, backlog E7): replays what the client missed (from
 * `Last-Event-ID`, or the recent events), then pushes new events as they're committed. Each message has the
 * event's id, so a reconnecting browser `EventSource` resumes where it stopped.
 */
class EnvEventBus(
    private val history: EventHistory,
    private val timeout: Duration = Duration.ofMinutes(30),
    private val newEmitter: (Duration) -> SseEmitter = { SseEmitter(it.toMillis()) },
) {
    private class Subscriber(val emitter: SseEmitter) {
        /** Highest id sent, so replay and live delivery never send an event twice. */
        var lastId = 0L
    }

    private val subscribers = ConcurrentHashMap<String, MutableSet<Subscriber>>()

    fun subscribe(namespace: String, lastEventId: Long?): SseEmitter {
        val sub = Subscriber(newEmitter(timeout))
        val set = subscribers.computeIfAbsent(namespace) { CopyOnWriteArraySet() }
        set += sub // before the replay, so nothing committed meanwhile is missed
        val drop = Runnable { set -= sub }
        sub.emitter.onCompletion(drop)
        sub.emitter.onTimeout(drop)
        sub.emitter.onError { drop.run() }
        history.events(namespace, lastEventId).forEach { send(sub, it) }
        return sub.emitter
    }

    /** Runs after the storing transaction commits (or at once when there is none). */
    @TransactionalEventListener(fallbackExecution = true)
    fun on(published: EnvEventPublished) {
        subscribers[published.event.namespace]?.forEach { send(it, published.event) }
    }

    fun subscriberCount(namespace: String) = subscribers[namespace]?.size ?: 0

    private fun send(sub: Subscriber, event: EventRecord): Unit = synchronized(sub) {
        val id = event.id ?: return
        if (id <= sub.lastId) return
        try {
            sub.emitter.send(SseEmitter.event().id(id.toString()).name(event.type).data(EnvEventView(event), MediaType.APPLICATION_JSON))
            sub.lastId = id
        } catch (e: IOException) {
            subscribers[event.namespace]?.remove(sub)
            sub.emitter.completeWithError(e)
        } catch (e: IllegalStateException) { // already completed
            subscribers[event.namespace]?.remove(sub)
        }
    }
}
