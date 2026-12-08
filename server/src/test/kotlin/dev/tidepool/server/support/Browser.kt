package dev.tidepool.server.support

import java.net.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** A cookie-keeping HTTP client for page tests: dev login, then GET/POST like a browser (with the CSRF token). */
class Browser(private val port: Int) {
    private val http = HttpClient.newBuilder().cookieHandler(CookieManager()).build()
    private var csrf: String? = null

    fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).build(), HttpResponse.BodyHandlers.ofString())
            .also { res -> Regex("""name="_csrf" (?:value|content)="([^"]+)"""").find(res.body())?.let { csrf = it.groupValues[1] } }

    fun login(name: String): Browser {
        get("/login")
        check(post("/login", mapOf("username" to name, "password" to "dev")).statusCode() == 302) { "dev login failed" }
        return this
    }

    fun post(path: String, form: Map<String, String> = emptyMap(), headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val body = (form + ("_csrf" to (csrf ?: ""))).entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, Charsets.UTF_8) }
        val req = HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }
}
