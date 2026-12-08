package dev.tidepool.server.web

import dev.tidepool.server.envs.EnvService
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Env list (backlog F2): `/` shows every env, `/?mine` only yours; the table refreshes itself. */
@Controller
class EnvListController(private val envs: EnvService) {

    @GetMapping("/")
    fun list(auth: Authentication, @RequestParam(required = false) mine: String?, model: Model): String {
        fill(auth, mine != null, model)
        return "index"
    }

    /** The table alone, for htmx's periodic refresh. */
    @GetMapping("/envs/table")
    fun table(auth: Authentication, @RequestParam(required = false) mine: String?, model: Model): String {
        fill(auth, mine != null, model)
        return "index :: table"
    }

    private fun fill(auth: Authentication, mine: Boolean, model: Model) {
        model.addAttribute("mine", mine)
        model.addAttribute("envs", envs.list(if (mine) TidepoolUser.of(auth).handle else null))
    }
}

data class TextPart(val text: String, val link: Boolean)

/** Formatting helpers for templates: `${@fmt.left(env.expiresAt)}`. */
@Component("fmt")
class Formats(private val clock: Clock = Clock.systemUTC()) {
    private val time = DateTimeFormatter.ofPattern("d MMM HH:mm")

    /** Time until [at]: `23h 10m`, `2d 4h`, `12m`, or `expired`. */
    fun left(at: Instant): String {
        val d = Duration.between(clock.instant(), at)
        if (d.isNegative || d.isZero) return "expired"
        return when {
            d.toDays() > 0 -> "${d.toDays()}d ${d.toHoursPart()}h"
            d.toHours() > 0 -> "${d.toHours()}h ${d.toMinutesPart()}m"
            else -> "${d.toMinutes().coerceAtLeast(1)}m"
        }
    }

    fun ago(at: Instant): String = Duration.between(at, clock.instant()).let {
        when {
            it.toDays() > 0 -> "${it.toDays()}d ago"
            it.toHours() > 0 -> "${it.toHours()}h ago"
            else -> "${it.toMinutes()}m ago"
        }
    }

    /** Text split so URLs can be rendered as links: `${@fmt.parts(step.detail)}`. */
    fun parts(text: String?): List<TextPart> = text.orEmpty().split(Regex("(?<=\\s)|(?=\\s)")).map { TextPart(it, it.startsWith("https://") || it.startsWith("http://")) }

    fun time(at: Instant?): String = at?.let { time.format(it.atZone(ZoneId.of("UTC"))) + " UTC" } ?: ""
}
