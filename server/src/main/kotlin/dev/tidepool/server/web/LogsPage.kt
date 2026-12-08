package dev.tidepool.server.web

import dev.tidepool.server.api.PodLogs
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam

/**
 * A service's logs in an env (backlog F5): the last lines rendered with the page; "Follow" streams new lines
 * from `/api/v1/envs/{ns}/logs/{svc}?follow=true` into the page until it's switched off.
 */
@Controller
class LogsPage(private val envs: EnvService, private val logs: PodLogs) {

    @GetMapping("/envs/{ns}/logs/{svc}")
    fun page(@PathVariable ns: String, @PathVariable svc: String, @RequestParam(defaultValue = "200") tail: Int, model: Model): String {
        val lines = tail.coerceIn(1, 5000)
        model.addAttribute("ns", ns)
        model.addAttribute("svc", svc)
        model.addAttribute("tail", lines)
        try {
            val env = envs.get(ns)
            model.addAttribute("services", env.services.map { it.name })
            model.addAttribute("log", logs.tail(ns, svc, lines))
        } catch (e: EnvRequestException) {
            model.addAttribute("error", e.message)
        } catch (e: Exception) {
            model.addAttribute("error", "Couldn't read the logs: ${e.message}")
        }
        return "logs"
    }
}
