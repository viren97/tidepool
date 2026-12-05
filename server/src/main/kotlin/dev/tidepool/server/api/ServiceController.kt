package dev.tidepool.server.api

import dev.tidepool.server.envs.EnvService
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

/** `/api/v1/services*` and env logs from MVP.md §8 (backlog E6b). */
@RestController
class ServiceController(private val catalog: ServiceCatalog, private val logs: PodLogs, private val envs: EnvService) {

    @GetMapping("/api/v1/services")
    fun services(): List<ServiceSummary> = catalog.services()

    @GetMapping("/api/v1/services/{svc}/images")
    fun images(@PathVariable svc: String, @RequestParam(defaultValue = "10") limit: Int): List<ImageView> =
        catalog.images(svc, limit.coerceIn(1, 100))

    @GetMapping("/api/v1/services/{svc}/builds")
    fun builds(@PathVariable svc: String, @RequestParam(required = false) ref: String?): List<BuildView> = catalog.builds(svc, ref)

    /** Plain text; with `follow=true` the response stays open and streams new lines. */
    @GetMapping("/api/v1/envs/{ns}/logs/{svc}")
    fun logs(
        @PathVariable ns: String,
        @PathVariable svc: String,
        @RequestParam(defaultValue = "200") tail: Int,
        @RequestParam(defaultValue = "false") follow: Boolean,
    ): ResponseEntity<StreamingResponseBody> {
        envs.get(ns) // 404 with a suggestion for unknown envs
        val lines = tail.coerceIn(1, 5000)
        val body = if (follow) StreamingResponseBody { out -> logs.follow(ns, svc, lines, out) }
        else logs.tail(ns, svc, lines).toByteArray().let { bytes -> StreamingResponseBody { it.write(bytes) } }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(body)
    }
}
