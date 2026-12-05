package dev.tidepool.server.integrations.github

import org.kohsuke.github.GitHubBuilder
import org.kohsuke.github.authorization.AuthorizationProvider
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** The GitHub App from the `tidepool/github` secret (MVP.md §6.3). */
data class GitHubAppCredentials(
    val appId: String,
    val installationId: Long,
    /** PEM, as GitHub downloads it (`BEGIN RSA PRIVATE KEY`) or PKCS#8 (`BEGIN PRIVATE KEY`). */
    val privateKeyPem: String,
    val apiUrl: String = "https://api.github.com",
) {
    override fun toString() = "GitHubAppCredentials(appId=$appId, installationId=$installationId, apiUrl=$apiUrl)"
}

/** An installation access token and when GitHub expires it (1 h after creation). */
data class InstallationToken(val token: String, val expiresAt: Instant) {
    override fun toString() = "InstallationToken(expiresAt=$expiresAt)"
}

/** Exchanges an app JWT for an installation token. The default calls GitHub through hub4j. */
fun interface InstallationTokenFetcher {
    fun fetch(appJwt: String, credentials: GitHubAppCredentials): InstallationToken
}

object Hub4jTokenFetcher : InstallationTokenFetcher {
    override fun fetch(appJwt: String, credentials: GitHubAppCredentials): InstallationToken {
        val token = GitHubBuilder().withEndpoint(credentials.apiUrl).withJwtToken(appJwt).build()
            .app.getInstallationById(credentials.installationId).createToken().create()
        return InstallationToken(token.token, token.expiresAt.toInstant())
    }
}

/**
 * GitHub App authentication (backlog D2): signs a short-lived app JWT (RS256) and exchanges it for an
 * installation token, cached and refreshed [refreshBefore] ahead of expiry. Also a hub4j
 * [AuthorizationProvider], so `GitHubBuilder().withAuthorizationProvider(auth)` gets a client that
 * always carries a valid installation token. Thread-safe.
 */
class GitHubAppAuth(
    private val credentials: GitHubAppCredentials,
    private val fetcher: InstallationTokenFetcher = Hub4jTokenFetcher,
    private val clock: Clock = Clock.systemUTC(),
    private val refreshBefore: Duration = Duration.ofMinutes(5),
) : AuthorizationProvider {

    private val key: PrivateKey = PemKeys.rsaPrivateKey(credentials.privateKeyPem)

    @Volatile
    private var cached: InstallationToken? = null

    override fun getEncodedAuthorization(): String = "token ${installationToken()}"

    /** A valid installation token, fetched again when it's within [refreshBefore] of expiring. */
    fun installationToken(): String {
        cached?.takeIf { fresh(it) }?.let { return it.token }
        synchronized(this) {
            cached?.takeIf { fresh(it) }?.let { return it.token }
            return fetcher.fetch(appJwt(), credentials).also { cached = it }.token
        }
    }

    /**
     * The app JWT: issued 60 s in the past (GitHub's advice for clock drift), valid 9 minutes
     * (GitHub's maximum is 10), issuer = app id.
     */
    fun appJwt(): String {
        val now = clock.instant().epochSecond
        val header = b64("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val payload = b64("""{"iat":${now - 60},"exp":${now + 540},"iss":"${credentials.appId}"}""".toByteArray())
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(key)
            update("$header.$payload".toByteArray())
        }.sign()
        return "$header.$payload.${b64(signature)}"
    }

    private fun fresh(token: InstallationToken) = clock.instant() < token.expiresAt - refreshBefore

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** Reads RSA private keys from PEM, including the PKCS#1 form GitHub hands out, which Java can't read directly. */
object PemKeys {
    private val rsaAlgorithmIdentifier = byteArrayOf(
        0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00,
    )

    fun rsaPrivateKey(pem: String): PrivateKey {
        val pkcs1 = pem.contains("BEGIN RSA PRIVATE KEY")
        val der = Base64.getMimeDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))
        val pkcs8 = if (pkcs1) wrapPkcs1(der) else der
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
    }

    /** PKCS#8 = SEQUENCE { INTEGER 0, AlgorithmIdentifier(rsaEncryption), OCTET STRING(pkcs1) }. */
    private fun wrapPkcs1(pkcs1: ByteArray): ByteArray {
        val version = byteArrayOf(0x02, 0x01, 0x00)
        val octet = byteArrayOf(0x04) + length(pkcs1.size) + pkcs1
        val body = version + rsaAlgorithmIdentifier + octet
        return byteArrayOf(0x30) + length(body.size) + body
    }

    private fun length(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
}
