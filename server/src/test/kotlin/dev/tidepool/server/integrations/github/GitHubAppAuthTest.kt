package dev.tidepool.server.integrations.github

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class GitHubAppAuthTest {

    private val keys: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun pem(type: String, der: ByteArray) =
        "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $type-----\n"

    private val pkcs8Pem = pem("PRIVATE KEY", keys.private.encoded)

    /** A 2048-bit PKCS#8 key has a fixed 26-byte header before the PKCS#1 key. */
    private val pkcs1Pem = pem("RSA PRIVATE KEY", keys.private.encoded.copyOfRange(26, keys.private.encoded.size))

    private class MutableClock(var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }

    private val clock = MutableClock(Instant.parse("2026-12-05T10:00:00Z"))

    private fun creds(pem: String = pkcs1Pem, apiUrl: String = "https://api.github.com") = GitHubAppCredentials("123", 456, pem, apiUrl)

    private fun decode(part: String) = String(Base64.getUrlDecoder().decode(part))

    @Test
    fun `app jwt is RS256, signed by the app key, issued with clock drift room`() {
        val jwt = GitHubAppAuth(creds(), { _, _ -> error("unused") }, clock).appJwt()
        val (header, payload, sig) = jwt.split('.')
        assertEquals("""{"alg":"RS256","typ":"JWT"}""", decode(header))
        val now = clock.now.epochSecond
        assertEquals("""{"iat":${now - 60},"exp":${now + 540},"iss":"123"}""", decode(payload))
        val ok = Signature.getInstance("SHA256withRSA").apply {
            initVerify(keys.public)
            update("$header.$payload".toByteArray())
        }.verify(Base64.getUrlDecoder().decode(sig))
        assertTrue(ok)
    }

    @Test
    fun `reads both PKCS1 and PKCS8 keys`() {
        assertEquals(keys.private, PemKeys.rsaPrivateKey(pkcs1Pem))
        assertEquals(keys.private, PemKeys.rsaPrivateKey(pkcs8Pem))
    }

    @Test
    fun `installation token is cached and refreshed before it expires`() {
        var calls = 0
        val auth = GitHubAppAuth(creds(), { jwt, c ->
            calls++
            assertEquals(456, c.installationId)
            assertEquals(3, jwt.split('.').size)
            InstallationToken("ghs_$calls", clock.now.plusSeconds(3600))
        }, clock)

        assertEquals("ghs_1", auth.installationToken())
        clock.now = clock.now.plusSeconds(3600 - 301) // 5 min + 1 s before expiry
        assertEquals("token ghs_1", auth.encodedAuthorization)
        assertEquals(1, calls)

        clock.now = clock.now.plusSeconds(2) // now inside the 5-minute window
        assertEquals("ghs_2", auth.installationToken())
        assertEquals(2, calls)
    }

    @Test
    fun `credentials and tokens never print secrets`() {
        assertFalse(creds().toString().contains("PRIVATE"))
        assertFalse(InstallationToken("ghs_secret", Instant.EPOCH).toString().contains("ghs_secret"))
    }

    @Test
    fun `hub4j fetcher exchanges the jwt for an installation token`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val seenAuth = mutableListOf<String>()
        fun reply(path: String, body: String) = server.createContext(path) { ex ->
            seenAuth += ex.requestHeaders.getFirst("Authorization") ?: ""
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(if (ex.requestMethod == "POST") 201 else 200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        reply("/app/installations/456/access_tokens", """{"token":"ghs_live","expires_at":"2026-12-05T11:00:00Z"}""")
        reply("/app/installations/456", """{"id":456,"access_tokens_url":"$base/app/installations/456/access_tokens"}""")
        reply("/app", """{"id":123,"slug":"tidepool"}""")
        server.start()
        try {
            val token = Hub4jTokenFetcher.fetch("jwt.value.sig", creds(apiUrl = base))
            assertEquals(InstallationToken("ghs_live", Instant.parse("2026-12-05T11:00:00Z")), token)
            assertTrue(seenAuth.all { it == "Bearer jwt.value.sig" }, seenAuth.toString())
        } finally {
            server.stop(0)
        }
    }
}
