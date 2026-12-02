package dev.tidepool.core.tide

import com.fasterxml.jackson.annotation.JsonProperty

/**
 * A service's `tide.yaml` (MVP.md §5). It lives at the root of each service repo and is read at the
 * same commit as the image. Validation of the values (formats, lengths, references) is a separate step.
 */
data class TideFile(
    /** Service name, e.g. `orders-api`. */
    val service: String,
    /** Image repository without a tag, e.g. `<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api`. */
    val image: String,
    val github: GitHubSource,
    val build: BuildSettings = BuildSettings(),
    /** Tag used when a command names the service without one. */
    val defaultTag: String = DEFAULT_TAG,
    /** Container port. Omitted for services that only run jobs or consume messages. */
    val port: Int? = null,
    /** HTTP path for readiness and liveness probes. */
    val health: String? = null,
    /** When true the service gets a public route `https://<service>-<namespace>.<baseDomain>`. */
    val expose: Boolean = false,
    val resources: Resources? = null,
    val requires: Requirements = Requirements(),
    /** Container env vars. Values may hold `{{ … }}` templates, rendered at deploy time. */
    val env: Map<String, String> = emptyMap(),
    val notify: Notify? = null,
) {
    companion object {
        const val DEFAULT_TAG = "main"
    }
}

/** Where the service's code and build workflow live. */
data class GitHubSource(
    /** `owner/name`, e.g. `acme/orders-api`. */
    val repo: String,
    /** Workflow file name under `.github/workflows/`. */
    val workflow: String = "build.yml",
)

data class BuildSettings(
    /** How long to wait for the image build, as written (`30m`, `1h`). Parsed during validation. */
    val timeout: String = "30m",
)

/** Container requests, in Kubernetes quantity notation (`250m`, `512Mi`). */
data class Resources(
    val cpu: String? = null,
    val memory: String? = null,
)

/** What the service needs in its env. Every infra entry is optional. */
data class Requirements(
    /** Other services this one calls. Resolved recursively, each at its own `defaultTag`. */
    val services: List<String> = emptyList(),
    val postgres: PostgresRequirement? = null,
    val kafka: KafkaRequirement? = null,
    val redis: RedisRequirement? = null,
)

data class PostgresRequirement(
    /** Database name inside the env's shared Postgres. */
    val database: String,
    val data: DataMode = DataMode.EMPTY,
    /** Command run in the service image before it starts, e.g. `["./bin/migrate", "up"]`. */
    val migrate: List<String> = emptyList(),
    /** SQL file inside the image, loaded after migrations when `data` is `seed`. */
    val seed: String? = null,
)

enum class DataMode {
    @JsonProperty("empty") EMPTY,
    @JsonProperty("seed") SEED,
}

data class KafkaRequirement(
    val topics: List<String> = emptyList(),
)

/** `redis: {}`. There are no options yet; its presence is what matters. */
class RedisRequirement {
    override fun equals(other: Any?) = other is RedisRequirement
    override fun hashCode() = 0
    override fun toString() = "RedisRequirement"
}

data class Notify(
    /** Extra Slack channel for this service's env events, e.g. `#orders-team`. */
    val channel: String? = null,
)
