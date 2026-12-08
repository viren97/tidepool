package dev.tidepool.server.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.AuthenticationProvider
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.Authentication
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.filter.OncePerRequestFilter

/**
 * `tidepool.auth` (backlog F1). `slack`: "Sign in with Slack" (OIDC, MVP.md §6.4). `dev`: a name-only login for
 * the local environment, where Slack's https-only redirect can't work. Never use `dev` on a shared cluster.
 */
@ConfigurationProperties("tidepool.auth")
data class AuthProperties(
    val mode: Mode = Mode.SLACK,
    val slackClientId: String = "",
    val slackClientSecret: String = "",
    /** Empty: any Slack account that can sign in (MVP.md §6.5 `slack.allowedEmailDomains`). */
    val allowedEmailDomains: List<String> = emptyList(),
    /** Trust `X-Tidepool-User` on API calls. Tests and local scripts only: anyone could claim any user. */
    val trustUserHeader: Boolean = false,
) {
    enum class Mode { SLACK, DEV }

    val slackConfigured get() = slackClientId.isNotBlank() && slackClientSecret.isNotBlank()
}

/** The signed-in person as Tidepool knows them: [handle] is what env `owner` holds. */
data class TidepoolUser(val handle: String, val email: String?, val name: String) {
    companion object {
        /** `asha.k@acme.com` → `asha-k`: the same mapping the Slack adapter uses (G6). */
        fun handleFromEmail(email: String) = email.substringBefore('@').lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

        fun of(auth: Authentication): TidepoolUser = when (val p = auth.principal) {
            is OidcUser -> TidepoolUser(handleFromEmail(p.email ?: p.subject ?: "unknown"), p.email, p.fullName ?: p.email ?: p.subject ?: "unknown")
            else -> TidepoolUser(auth.name, null, auth.name)
        }
    }
}

const val USER_HEADER = "X-Tidepool-User"

@Configuration
class AuthConfig {

    /** Only in a web server: contexts without one (job-runner tests) have no `HttpSecurity`. */
    @Bean
    @ConditionalOnWebApplication
    fun securityFilterChain(http: HttpSecurity, props: AuthProperties): SecurityFilterChain {
        val api = RequestMatcher { it.requestURI.startsWith("/api/") }
        http
            .authorizeHttpRequests {
                it.requestMatchers("/actuator/health/**", "/api/github/webhook", "/login", "/css/**", "/webjars/**", "/error").permitAll()
                    .anyRequest().authenticated()
            }
            // API calls get 401, pages go to the login page.
            .exceptionHandling {
                it.defaultAuthenticationEntryPointFor(HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), api)
                    .defaultAuthenticationEntryPointFor(LoginUrlAuthenticationEntryPoint("/login"), RequestMatcher { true })
            }
            // The API is called with the session cookie (SameSite=Lax) or, in tests, the trusted header; pages use CSRF tokens.
            .csrf { it.ignoringRequestMatchers(api) }
            .logout { it.logoutSuccessUrl("/login?logout") }
        if (props.trustUserHeader) http.addFilterBefore(UserHeaderFilter(), UsernamePasswordAuthenticationFilter::class.java)
        when (props.mode) {
            AuthProperties.Mode.DEV -> http
                .authenticationProvider(DevLoginProvider())
                .formLogin { it.loginPage("/login").defaultSuccessUrl("/", false).permitAll() }
            // Until the Slack app exists (MVP.md §6.4) nobody can sign in; the login page says why.
            AuthProperties.Mode.SLACK -> if (props.slackConfigured) http.oauth2Login {
                it.loginPage("/login")
                    .clientRegistrationRepository(InMemoryClientRegistrationRepository(slack(props)))
                    .userInfoEndpoint { u -> u.oidcUserService(AllowedDomainsUserService(props.allowedEmailDomains)) }
            } else {
                LoggerFactory.getLogger(AuthConfig::class.java).warn("Slack sign-in isn't configured (tidepool.auth.slack-client-id); the UI can't be used")
            }
        }
        return http.build()
    }

    /** Slack's OIDC endpoints, set here so startup needs no discovery call. Redirect: `/login/oauth2/code/slack`. */
    private fun slack(props: AuthProperties): ClientRegistration {
        return ClientRegistration.withRegistrationId("slack")
            .clientId(props.slackClientId)
            .clientSecret(props.slackClientSecret)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
            .scope("openid", "email", "profile")
            .authorizationUri("https://slack.com/openid/connect/authorize")
            .tokenUri("https://slack.com/api/openid.connect.token")
            .jwkSetUri("https://slack.com/openid/connect/keys")
            .userInfoUri("https://slack.com/api/openid.connect.userInfo")
            .userNameAttributeName("sub")
            .issuerUri("https://slack.com")
            .clientName("Slack")
            .build()
    }
}

/** Refuses Slack accounts outside the allowed email domains. */
class AllowedDomainsUserService(private val domains: List<String>) : OidcUserService() {
    override fun loadUser(userRequest: OidcUserRequest): OidcUser {
        val user = super.loadUser(userRequest)
        if (!allowed(user.email, domains)) {
            throw OAuth2AuthenticationException(OAuth2Error("access_denied", "${user.email} isn't in an allowed email domain", null))
        }
        return user
    }

    companion object {
        fun allowed(email: String?, domains: List<String>) =
            domains.isEmpty() || (email != null && domains.any { email.endsWith("@$it", ignoreCase = true) })
    }
}

/** Dev mode: any lowercase name signs in, no password. */
class DevLoginProvider : AuthenticationProvider {
    override fun authenticate(authentication: Authentication): Authentication {
        val name = authentication.name.trim()
        if (!name.matches(Regex("[a-z][a-z0-9-]{1,19}"))) throw BadCredentialsException("Use a lowercase name like asha")
        return UsernamePasswordAuthenticationToken.authenticated(name, null, listOf(SimpleGrantedAuthority("ROLE_USER")))
    }

    override fun supports(authentication: Class<*>) = UsernamePasswordAuthenticationToken::class.java.isAssignableFrom(authentication)
}

/** `tidepool.auth.trust-user-header`: the header names the user for this request. */
class UserHeaderFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        request.getHeader(USER_HEADER)?.takeIf { it.isNotBlank() }?.let {
            SecurityContextHolder.getContext().authentication =
                UsernamePasswordAuthenticationToken.authenticated(it, null, listOf(SimpleGrantedAuthority("ROLE_USER")))
        }
        chain.doFilter(request, response)
    }
}
