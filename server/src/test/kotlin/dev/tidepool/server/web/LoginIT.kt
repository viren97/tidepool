package dev.tidepool.server.web

import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.net.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** Pages need a signed-in user; the dev login works end to end (backlog F1). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["tidepool.jobs.enabled=false", "tidepool.auth.mode=dev"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class LoginIT(@Value("\${local.server.port}") private val port: Int) {
    private val http = HttpClient.newBuilder().cookieHandler(CookieManager()).build()

    private fun get(path: String) = http.send(HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).build(), HttpResponse.BodyHandlers.ofString())

    @Test
    fun `pages redirect to login, the API answers 401`() {
        val page = get("/")
        assertEquals(302, page.statusCode())
        assertTrue(page.headers().firstValue("Location").get().endsWith("/login"))
        assertEquals(401, get("/api/v1/envs").statusCode())
        assertEquals(200, get("/actuator/health/liveness").statusCode())
    }

    @Test
    fun `dev login signs in and shows the handle`() {
        val login = get("/login")
        val csrf = Regex("""name="_csrf" value="([^"]+)"""").find(login.body())!!.groupValues[1]
        val form = "username=asha&password=dev&_csrf=" + URLEncoder.encode(csrf, Charsets.UTF_8)
        val posted = http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/login"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(302, posted.statusCode())
        val home = get("/")
        assertEquals(200, home.statusCode())
        assertTrue(home.body().contains("@asha"), home.body())
        assertTrue(home.body().contains("No envs yet") || home.body().contains("<table"))
        assertEquals(200, get("/api/v1/envs?owner=me").statusCode())
    }
}

/** Slack mode without the Slack app's credentials still starts, and says why nobody can sign in. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["tidepool.jobs.enabled=false"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class SlackLoginNotConfiguredIT(@Value("\${local.server.port}") private val port: Int) {
    @Test
    fun `login page explains the missing setup`() {
        val res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:$port/login")).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode())
        assertTrue(res.body().contains("Slack sign-in isn't set up yet"), res.body())
    }
}
