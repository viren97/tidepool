package dev.tidepool.core.tide

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * A service's `tide.yaml` (MVP.md §5). It lives at the root of each service repo and is read at the
 * same commit as the image. Field rules are Bean Validation annotations; [TideValidator] runs them plus the
 * cross-field and list-element checks.
 */
data class TideFile(
    /** Service name, e.g. `orders-api`. */
    @field:NotBlank
    @field:Size(max = 30)
    @field:Pattern(regexp = TideRules.DNS_LABEL, message = TideRules.DNS_LABEL_MESSAGE)
    val service: String,
    /** Image repository without a tag, e.g. `<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api`. */
    @field:NotBlank
    @field:Pattern(regexp = TideRules.IMAGE_REPO, message = "must be an image repository without a tag or digest")
    val image: String,
    @field:Valid
    val github: GitHubSource,
    @field:Valid
    val build: BuildSettings = BuildSettings(),
    /** Tag used when a command names the service without one. */
    @field:Pattern(regexp = TideRules.IMAGE_TAG, message = "must be a valid image tag")
    val defaultTag: String = DEFAULT_TAG,
    /** Container port. Omitted for services that only run jobs or consume messages. */
    @field:Min(1)
    @field:Max(65535)
    val port: Int? = null,
    /** HTTP path for readiness and liveness probes. */
    @field:Pattern(regexp = "/\\S*", message = "must be a path starting with '/'")
    val health: String? = null,
    /** When true the service gets a public route `https://<service>-<namespace>.<baseDomain>`. */
    val expose: Boolean = false,
    @field:Valid
    val resources: Resources? = null,
    @field:Valid
    val requires: Requirements = Requirements(),
    /** Container env vars. Values may hold `{{ … }}` templates, rendered at deploy time. */
    val env: Map<String, String> = emptyMap(),
    @field:Valid
    val notify: Notify? = null,
) {
    companion object {
        const val DEFAULT_TAG = "main"
    }
}

/** Where the service's code and build workflow live. */
data class GitHubSource(
    /** `owner/name`, e.g. `acme/orders-api`. */
    @field:Pattern(regexp = "[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", message = "must be 'owner/name'")
    val repo: String,
    /** Workflow file name under `.github/workflows/`. */
    @field:Pattern(regexp = "[A-Za-z0-9_.-]+\\.ya?ml", message = "must be a workflow file name like 'build.yml'")
    val workflow: String = "build.yml",
)

data class BuildSettings(
    /** How long to wait for the image build: a whole number of seconds, minutes or hours (`90s`, `30m`, `1h`). */
    @field:Pattern(regexp = TideRules.DURATION, message = "must be a duration like '30m', '1h' or '90s'")
    val timeout: String = "30m",
)

/** Container requests, in Kubernetes quantity notation (`250m`, `512Mi`). */
data class Resources(
    @field:Pattern(regexp = "[0-9]+m|[0-9]+(\\.[0-9]+)?", message = "must be a CPU quantity like '250m' or '1'")
    val cpu: String? = null,
    @field:Pattern(regexp = "[0-9]+([KMGT]i?)?", message = "must be a memory quantity like '512Mi' or '1Gi'")
    val memory: String? = null,
)

/** What the service needs in its env. Every infra entry is optional. */
data class Requirements(
    /** Other services this one calls. Resolved recursively, each at its own `defaultTag`. */
    val services: List<String> = emptyList(),
    @field:Valid
    val postgres: PostgresRequirement? = null,
    @field:Valid
    val kafka: KafkaRequirement? = null,
    val redis: RedisRequirement? = null,
)

data class PostgresRequirement(
    /** Database name inside the env's shared Postgres. */
    @field:Pattern(regexp = "[a-z_][a-z0-9_]{0,62}", message = "must be lowercase letters, digits and '_', starting with a letter or '_', at most 63 chars")
    val database: String,
    val data: DataMode = DataMode.EMPTY,
    /** Command run in the service image before it starts, e.g. `["./bin/migrate", "up"]`. */
    val migrate: List<String> = emptyList(),
    /** SQL file inside the image, loaded after migrations when `data` is `seed`. */
    @field:Pattern(regexp = "\\S+", message = "must be a file path inside the image")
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
    @field:Pattern(regexp = "#[a-z0-9_-]{1,80}", message = "must be a Slack channel like '#orders-team'")
    val channel: String? = null,
)
