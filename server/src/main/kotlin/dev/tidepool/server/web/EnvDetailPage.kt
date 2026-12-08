package dev.tidepool.server.web

import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvEventView
import dev.tidepool.server.envs.RefreshEnvRequest
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.envs.TidepoolProperties
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes

/**
 * Env detail (backlog F4b): status, the last job's steps (build progress links included), URLs, images and recent
 * events, kept live by the env's SSE stream; buttons for refresh, extend, keep tonight, recreate and delete.
 */
@Controller
class EnvDetailPage(private val envs: EnvService, private val events: EventRepository, private val props: TidepoolProperties) {

    @GetMapping("/envs/{ns}")
    fun page(auth: Authentication, @PathVariable ns: String, model: Model): String {
        val env = try {
            envs.get(ns)
        } catch (e: EnvRequestException) {
            model.addAttribute("error", e.message)
            return "env-missing"
        }
        val me = TidepoolUser.of(auth).handle
        model.addAttribute("env", env)
        model.addAttribute("canDelete", me == env.owner || me in props.admins)
        model.addAttribute("events", events.findTop50ByNamespaceOrderByIdDesc(ns).map(::EnvEventView))
        return "env"
    }

    /** The status card alone, re-fetched when an event arrives. */
    @GetMapping("/envs/{ns}/status")
    fun status(@PathVariable ns: String, model: Model): String {
        model.addAttribute("env", envs.get(ns))
        return "env :: status"
    }

    @PostMapping("/envs/{ns}/refresh")
    fun refresh(auth: Authentication, @PathVariable ns: String, @RequestParam(required = false) resetData: String?, flash: RedirectAttributes) =
        act(ns, flash) { envs.refresh(user(auth), ns, RefreshEnvRequest(resetData = resetData != null)); "Refresh queued" }

    @PostMapping("/envs/{ns}/extend")
    fun extend(auth: Authentication, @PathVariable ns: String, @RequestParam ttl: String, flash: RedirectAttributes) =
        act(ns, flash) { envs.extend(user(auth), ns, ttl); "Extending by $ttl" }

    @PostMapping("/envs/{ns}/keep")
    fun keep(auth: Authentication, @PathVariable ns: String, flash: RedirectAttributes) =
        act(ns, flash) { envs.keepTonight(user(auth), ns).message }

    @PostMapping("/envs/{ns}/recreate")
    fun recreate(auth: Authentication, @PathVariable ns: String, @RequestParam(required = false) latest: String?, flash: RedirectAttributes) =
        act(ns, flash) { envs.recreate(user(auth), ns, latest != null); "Recreate queued" }

    @PostMapping("/envs/{ns}/retry")
    fun retry(auth: Authentication, @PathVariable ns: String, flash: RedirectAttributes) =
        act(ns, flash) { envs.retry(user(auth), ns); "Retrying from the failed step" }

    @PostMapping("/envs/{ns}/delete")
    fun delete(auth: Authentication, @PathVariable ns: String, flash: RedirectAttributes) =
        act(ns, flash) { envs.delete(user(auth), ns); "Delete queued" }

    private fun user(auth: Authentication) = TidepoolUser.of(auth).handle

    private fun act(ns: String, flash: RedirectAttributes, action: () -> String): String {
        try {
            flash.addFlashAttribute("notice", action())
        } catch (e: EnvRequestException) {
            flash.addFlashAttribute("error", e.message)
        }
        return "redirect:/envs/$ns"
    }
}
