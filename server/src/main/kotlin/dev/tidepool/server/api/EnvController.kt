package dev.tidepool.server.api

import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvEventBus
import org.springframework.http.MediaType
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvView
import dev.tidepool.server.envs.QueuedJob
import dev.tidepool.server.envs.RefreshEnvRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice

/** Who is asking. Set by the Slack adapter (G) and the UI login (F1); until those land, callers send it. */
const val USER_HEADER = "X-Tidepool-User"

data class ExtendRequest(val ttl: String? = null)

data class RecreateRequest(val latest: Boolean = false)

/** `/api/v1/envs*` from MVP.md §8. Changes answer `202` with the queued job; progress comes from `GET` and events. */
@RestController
@RequestMapping("/api/v1/envs")
class EnvController(private val envs: EnvService, private val bus: EnvEventBus) {

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun create(@RequestHeader(USER_HEADER) user: String, @RequestBody req: CreateEnvRequest): QueuedJob = envs.create(user, req)

    /** `?owner=me` lists the caller's envs; `?owner=asha` someone else's; nothing lists all. */
    @GetMapping
    fun list(@RequestHeader(USER_HEADER, required = false) user: String?, @RequestParam(required = false) owner: String?): List<EnvView> =
        envs.list(if (owner == "me") user ?: throw EnvRequestException(EnvRequestException.Kind.BAD_REQUEST, "owner=me needs $USER_HEADER") else owner)

    @GetMapping("/{ns}")
    fun get(@PathVariable ns: String): EnvView = envs.get(ns)

    /** Server-sent events; a reconnecting client sends `Last-Event-ID` and gets only what it missed. */
    @GetMapping("/{ns}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun events(@PathVariable ns: String, @RequestHeader("Last-Event-ID", required = false) lastEventId: Long?): SseEmitter {
        envs.get(ns) // 404 with a suggestion for unknown envs
        return bus.subscribe(ns, lastEventId)
    }

    @PostMapping("/{ns}/refresh")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun refresh(@RequestHeader(USER_HEADER) user: String, @PathVariable ns: String, @RequestBody(required = false) req: RefreshEnvRequest?): QueuedJob =
        envs.refresh(user, ns, req ?: RefreshEnvRequest())

    /** Not in MVP.md §8's list; Slack's `recreate` and the UI's Recreate button need it. */
    @PostMapping("/{ns}/recreate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun recreate(@RequestHeader(USER_HEADER) user: String, @PathVariable ns: String, @RequestBody(required = false) req: RecreateRequest?): QueuedJob =
        envs.recreate(user, ns, req?.latest ?: false)

    @PostMapping("/{ns}/extend")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun extend(@RequestHeader(USER_HEADER) user: String, @PathVariable ns: String, @RequestBody req: ExtendRequest): QueuedJob =
        envs.extend(user, ns, req.ttl)

    @DeleteMapping("/{ns}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun delete(@RequestHeader(USER_HEADER) user: String, @PathVariable ns: String): QueuedJob = envs.delete(user, ns)
}

/** Refusals become RFC 9457 problem details whose `detail` is the user-facing message. */
@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(EnvRequestException::class)
    fun refused(e: EnvRequestException): ProblemDetail = ProblemDetail.forStatusAndDetail(
        when (e.kind) {
            EnvRequestException.Kind.BAD_REQUEST -> HttpStatus.BAD_REQUEST
            EnvRequestException.Kind.NOT_FOUND -> HttpStatus.NOT_FOUND
            EnvRequestException.Kind.CONFLICT -> HttpStatus.CONFLICT
            EnvRequestException.Kind.FORBIDDEN -> HttpStatus.FORBIDDEN
        },
        e.message ?: "refused",
    )
}
