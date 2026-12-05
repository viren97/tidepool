package dev.tidepool.server.api

import dev.tidepool.core.command.Suggestions
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideFile
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildTracker
import java.time.Instant

data class ServiceSummary(val name: String, val repo: String, val requires: List<String>, val url: Boolean, val problem: String? = null)

data class ImageView(val tag: String, val digest: String, val pushedAt: Instant?, val buildUrl: String?)

data class BuildView(val id: Long, val tag: String?, val status: String, val conclusion: String?, val url: String, val sha: String, val createdAt: Instant)

/**
 * The deployable services and their images and builds (`services`, `images`, `builds` in MVP.md §8;
 * backlog E6b). A service is a repo in `tidepool.github.services` with a `tide.yaml` on its default branch.
 */
class ServiceCatalog(
    private val repos: Map<String, String>,
    private val tideFiles: TideFileSource,
    private val registry: ImageRegistry,
    private val builds: BuildTracker,
) {
    fun services(): List<ServiceSummary> = repos.toSortedMap().map { (name, repo) ->
        runCatching { tideFiles.load(name, null) }.fold(
            onSuccess = { tide ->
                if (tide == null) ServiceSummary(name, repo, emptyList(), false, "no tide.yaml on the default branch")
                else ServiceSummary(name, repo, requires(tide), tide.expose && tide.port != null)
            },
            onFailure = { ServiceSummary(name, repo, emptyList(), false, it.message) },
        )
    }

    /** Newest tags first, each with the run that built it when it's among the recent runs. */
    fun images(service: String, limit: Int = 10): List<ImageView> {
        val tide = tide(service)
        val runs = builds.runs(tide.github.repo, tide.github.workflow, limit = 50)
        return registry.recentTags(tide.image, limit).map { image ->
            ImageView(image.tag, image.digest, image.pushedAt, runs.firstOrNull { builds.tagOf(it) == image.tag }?.url)
        }
    }

    fun builds(service: String, ref: String? = null, limit: Int = 10): List<BuildView> {
        val tide = tide(service)
        return builds.runs(tide.github.repo, tide.github.workflow, ref, limit).map {
            BuildView(it.id, builds.tagOf(it), it.status, it.conclusion, it.url, it.headSha, it.createdAt)
        }
    }

    private fun tide(service: String): TideFile {
        if (service !in repos) {
            val hint = Suggestions.closest(service, repos.keys)?.let { " Did you mean \"$it\"?" } ?: ""
            throw EnvRequestException(EnvRequestException.Kind.NOT_FOUND, "Unknown service \"$service\".$hint See /tide services")
        }
        return tideFiles.load(service, null)
            ?: throw EnvRequestException(EnvRequestException.Kind.NOT_FOUND, "$service has no tide.yaml on its default branch")
    }

    private fun requires(tide: TideFile) = with(tide.requires) {
        services + listOfNotNull(postgres?.let { "postgres" }, kafka?.let { "kafka" }, redis?.let { "redis" })
    }
}
