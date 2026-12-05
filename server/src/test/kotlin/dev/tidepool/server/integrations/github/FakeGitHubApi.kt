package dev.tidepool.server.integrations.github

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** A tiny local GitHub API: exact path (without query) → JSON. Records requests as "METHOD path". */
class FakeGitHubApi : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val routes = mutableMapOf<String, Pair<Int, String>>()
    val requests = mutableListOf<String>()
    val bodies = mutableListOf<String>()
    val url get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { ex ->
            val key = "${ex.requestMethod} ${ex.requestURI.path}"
            requests += key + (ex.requestURI.query?.let { "?$it" } ?: "")
            bodies += ex.requestBody.readAllBytes().decodeToString()
            val (status, body) = routes[key] ?: (404 to """{"message":"Not Found"}""")
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
        }
        server.start()
    }

    fun on(method: String, path: String, body: String, status: Int = 200) = apply { routes["$method $path"] = status to body.replace("{base}", url) }

    override fun close() = server.stop(0)
}
