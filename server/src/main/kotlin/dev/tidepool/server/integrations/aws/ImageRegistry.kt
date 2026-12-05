package dev.tidepool.server.integrations.aws

import java.time.Instant

/** One tag of an image, newest first in listings. */
data class ImageTag(val tag: String, val digest: String, val pushedAt: Instant?)

/** A registry problem the user should see (missing repository, no access). */
class RegistryException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Where service images live (MVP.md §2: ECR in the MVP). [repository] is `tide.yaml`'s `image`, without a tag. */
interface ImageRegistry {
    /** `sha256:…` of [tag], or null when the tag isn't in the registry (yet). */
    fun digest(repository: String, tag: String): String?

    /** The newest tags, for `/tide images` and the UI tag picker. */
    fun recentTags(repository: String, limit: Int = 10): List<ImageTag>
}
