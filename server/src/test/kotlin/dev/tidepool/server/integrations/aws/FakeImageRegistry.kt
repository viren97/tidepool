package dev.tidepool.server.integrations.aws

import java.time.Instant

/** In-memory registry for tests: `push` tags, then read them back like ECR. */
class FakeImageRegistry : ImageRegistry {
    private val images = linkedMapOf<String, MutableList<ImageTag>>()

    fun push(repository: String, tag: String, digest: String, pushedAt: Instant = Instant.now()): FakeImageRegistry {
        val tags = images.getOrPut(repository) { mutableListOf() }
        tags.removeIf { it.tag == tag }
        tags += ImageTag(tag, digest, pushedAt)
        return this
    }

    override fun digest(repository: String, tag: String): String? = images[repository]?.firstOrNull { it.tag == tag }?.digest

    override fun recentTags(repository: String, limit: Int): List<ImageTag> =
        images[repository].orEmpty().sortedByDescending { it.pushedAt }.take(limit)
}
