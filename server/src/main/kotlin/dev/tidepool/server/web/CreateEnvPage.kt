package dev.tidepool.server.web

import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.ServiceRef
import dev.tidepool.server.schedule.ScheduleProperties
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam

/** A tag the picker offers: newest images first, with the state of the run that built it. */
data class TagOption(val tag: String, val build: String?, val buildUrl: String?)

/**
 * Create form (backlog F3): pick services, a tag for each (suggested from ECR with build status, or typed),
 * name, TTL, data, schedule, recreate-morning. Submitting queues the same CREATE job as `/tide up`.
 */
@Controller
class CreateEnvPage(private val envs: EnvService, private val catalog: ServiceCatalog, private val schedules: ScheduleProperties) {

    @GetMapping("/envs/new")
    fun form(model: Model): String {
        fill(model, emptyMap())
        return "new-env"
    }

    /** htmx: tag suggestions for one service, loaded when it's ticked. */
    @GetMapping("/envs/new/tags")
    fun tags(@RequestParam svc: String, model: Model): String {
        model.addAttribute("svc", svc)
        model.addAttribute("tags", runCatching { tagOptions(svc) }.getOrElse { emptyList() })
        return "new-env :: tags"
    }

    @PostMapping("/envs")
    fun create(auth: Authentication, @RequestParam form: Map<String, String>, model: Model): String {
        val services = form.keys.filter { it.startsWith("svc.") }.map { key ->
            val name = key.removePrefix("svc.")
            ServiceRef(name, form["tag.$name"]?.trim()?.takeIf { it.isNotEmpty() })
        }
        val req = CreateEnvRequest(
            services = services,
            name = form["name"]?.trim()?.takeIf { it.isNotEmpty() },
            ttl = form["ttl"]?.takeIf { it.isNotEmpty() },
            data = form["data"]?.takeIf { it.isNotEmpty() },
            build = form["build"] != null,
            wait = form["wait"] != null,
            schedule = form["schedule"]?.takeIf { it.isNotEmpty() },
            recreateMorning = form["recreateMorning"] != null,
        )
        return try {
            val queued = envs.create(TidepoolUser.of(auth).handle, req)
            "redirect:/envs/${queued.namespace}"
        } catch (e: EnvRequestException) {
            model.addAttribute("error", e.message)
            fill(model, form)
            "new-env"
        }
    }

    private fun fill(model: Model, form: Map<String, String>) {
        model.addAttribute("services", catalog.services())
        model.addAttribute("schedules", schedules.definitions.keys.sorted())
        model.addAttribute("defaultSchedule", schedules.default)
        model.addAttribute("form", form)
    }

    private fun tagOptions(svc: String): List<TagOption> {
        val builds = catalog.builds(svc, limit = 30).filter { it.tag != null }.groupBy { it.tag!! }.mapValues { it.value.first() }
        val images = catalog.images(svc, 15).map { TagOption(it.tag, builds[it.tag]?.let(::state) ?: "image ready", builds[it.tag]?.url) }
        // Tags still building have no image yet: offer them too, so --wait/--build make sense.
        val building = builds.filterKeys { tag -> images.none { it.tag == tag } }.filterValues { it.status != "completed" }
            .map { (tag, b) -> TagOption(tag, state(b), b.url) }
        return building + images
    }

    private fun state(b: dev.tidepool.server.api.BuildView) = when {
        b.status != "completed" -> "building"
        b.conclusion == "success" -> "built"
        else -> "build ${b.conclusion ?: "failed"}"
    }
}
