package dev.tidepool.server.local

import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.aws.ImageTag
import dev.tidepool.server.integrations.aws.RegistryException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * A Docker Registry HTTP API v2 (the `registry:2` image k3d runs) in place of ECR for local mode. Repositories are
 * `<imagePrefix>/<name>` (what pods pull); calls go to [api]. Push times come from each image's config `created`.
 */
class RegistryV2ImageRegistry(private val api: String, private val imagePrefix: String) : ImageRegistry {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = JsonMapper.builder().build()

    override fun digest(repository: String, tag: String): String? {
        val res = send(request("/v2/${name(repository)}/manifests/$tag").method("HEAD", HttpRequest.BodyPublishers.noBody()), repository)
        return when (res.statusCode()) {
            200 -> res.headers().firstValue("Docker-Content-Digest").orElseThrow { RegistryException("$api gave no digest for $repository:$tag") }
            404 -> null
            else -> throw RegistryException("$api answered ${res.statusCode()} for $repository:$tag")
        }
    }

    override fun recentTags(repository: String, limit: Int): List<ImageTag> {
        val name = name(repository)
        val res = send(request("/v2/$name/tags/list").GET(), repository)
        if (res.statusCode() == 404) return emptyList()
        val node: JsonNode? = json.readTree(res.body()).get("tags")?.takeIf { it.isArray }
        val tags: List<String> = node?.let { n -> (0 until n.size()).map { n.get(it).asString() } }.orEmpty()
        return tags.mapNotNull { tag -> digest(repository, tag)?.let { ImageTag(tag, it, created(name, it)) } }
            .sortedByDescending { it.pushedAt ?: Instant.EPOCH }.take(limit)
    }

    /** The image config's `created`; for a multi-platform index, the first image's. */
    private fun created(name: String, digest: String): Instant? = runCatching {
        var manifest = manifest(name, digest)
        manifest.get("manifests")?.takeIf { it.isArray && it.size() > 0 }?.get(0)?.get("digest")?.asString()?.let { manifest = manifest(name, it) }
        val config = manifest.get("config")?.get("digest")?.asString() ?: return null
        val blob = http.send(request("/v2/$name/blobs/$config").GET().build(), HttpResponse.BodyHandlers.ofString())
        json.readTree(blob.body()).get("created")?.asString()?.let(Instant::parse)
    }.getOrNull()

    private fun manifest(name: String, ref: String): JsonNode =
        json.readTree(http.send(request("/v2/$name/manifests/$ref").GET().build(), HttpResponse.BodyHandlers.ofString()).body())

    private fun name(repository: String): String {
        if (!repository.startsWith("$imagePrefix/")) throw RegistryException("$repository isn't in the local registry ($imagePrefix/<name>)")
        return repository.removePrefix("$imagePrefix/")
    }

    private fun request(path: String) = HttpRequest.newBuilder(URI.create(api.trimEnd('/') + path)).timeout(Duration.ofSeconds(10)).header("Accept", ACCEPT)

    private fun send(req: HttpRequest.Builder, repository: String): HttpResponse<String> = try {
        http.send(req.build(), HttpResponse.BodyHandlers.ofString())
    } catch (e: java.io.IOException) {
        throw RegistryException("Can't reach the local registry at $api for $repository: is it running (scripts/local/up.sh)?", e)
    }

    private companion object {
        const val ACCEPT = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
            "application/vnd.docker.distribution.manifest.v2+json, application/vnd.oci.image.manifest.v1+json"
    }
}
