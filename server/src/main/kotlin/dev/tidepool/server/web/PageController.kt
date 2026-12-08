package dev.tidepool.server.web

import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute

@Controller
class LoginController(private val auth: AuthProperties) {
    @GetMapping("/login")
    fun login(model: Model): String {
        model.addAttribute("devMode", auth.mode == AuthProperties.Mode.DEV)
        model.addAttribute("slackReady", auth.slackConfigured)
        return "login"
    }
}

/** Every page's layout shows who is signed in. */
@ControllerAdvice(annotations = [Controller::class])
class CurrentUserAdvice {
    @ModelAttribute("me")
    fun me(auth: Authentication?): TidepoolUser? = auth?.takeIf { it.isAuthenticated && it.name != "anonymousUser" }?.let(TidepoolUser::of)
}

@Controller
class HomeController {
    @GetMapping("/")
    fun home() = "index"
}
