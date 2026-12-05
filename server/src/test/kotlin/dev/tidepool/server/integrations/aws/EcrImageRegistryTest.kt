package dev.tidepool.server.integrations.aws

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.services.ecr.EcrClient
import software.amazon.awssdk.services.ecr.model.DescribeImagesRequest
import software.amazon.awssdk.services.ecr.model.DescribeImagesResponse
import software.amazon.awssdk.services.ecr.model.EcrException
import software.amazon.awssdk.services.ecr.model.ImageDetail
import software.amazon.awssdk.services.ecr.model.ImageNotFoundException
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException
import java.time.Instant

class EcrImageRegistryTest {

    private val repo = "123456789012.dkr.ecr.ap-south-1.amazonaws.com/orders-api"

    private fun image(digest: String, pushed: String, vararg tags: String) =
        ImageDetail.builder().imageDigest(digest).imagePushedAt(Instant.parse(pushed)).imageTags(*tags).build()

    /** EcrClient answering DescribeImages from a list, in pages of two, recording requests. */
    private class StubEcr(val images: List<ImageDetail>, val error: Exception? = null) : EcrClient {
        val requests = mutableListOf<DescribeImagesRequest>()
        override fun serviceName() = "ecr"
        override fun close() {}
        override fun describeImages(request: DescribeImagesRequest): DescribeImagesResponse {
            requests += request
            error?.let { throw it }
            if (request.imageIds().isNotEmpty()) {
                val tag = request.imageIds().single().imageTag()
                val hit = images.filter { tag in it.imageTags() }
                if (hit.isEmpty()) throw ImageNotFoundException.builder().message("not found").build()
                return DescribeImagesResponse.builder().imageDetails(hit).build()
            }
            val start = request.nextToken()?.toInt() ?: 0
            val page = images.drop(start).take(2)
            val next = (start + 2).takeIf { it < images.size }?.toString()
            return DescribeImagesResponse.builder().imageDetails(page).nextToken(next).build()
        }
    }

    private val images = listOf(
        image("sha256:old", "2026-11-01T00:00:00Z", "main-old"),
        image("sha256:main", "2026-12-01T00:00:00Z", "main", "sha-9f8e7d6"),
        image("sha256:pr", "2026-12-03T00:00:00Z", "pr-42", "sha-ab12cd3"),
    )

    @Test
    fun `digest of a tag`() {
        val ecr = StubEcr(images)
        assertEquals("sha256:pr", EcrImageRegistry(ecr).digest(repo, "pr-42"))
        val req = ecr.requests.single()
        assertEquals("123456789012", req.registryId())
        assertEquals("orders-api", req.repositoryName())
    }

    @Test
    fun `missing tag is null`() {
        assertNull(EcrImageRegistry(StubEcr(images)).digest(repo, "pr-99"))
    }

    @Test
    fun `recent tags newest first across pages`() {
        val tags = EcrImageRegistry(StubEcr(images)).recentTags(repo, limit = 4)
        assertEquals(listOf("pr-42", "sha-ab12cd3", "main", "sha-9f8e7d6"), tags.map { it.tag })
        assertEquals("sha256:pr", tags.first().digest)
    }

    @Test
    fun `missing repository and other errors are readable`() {
        val missing = StubEcr(images, RepositoryNotFoundException.builder().message("nope").build())
        assertEquals(
            "No ECR repository orders-api in account 123456789012",
            assertThrows<RegistryException> { EcrImageRegistry(missing).digest(repo, "main") }.message,
        )
        val denied = StubEcr(
            images,
            EcrException.builder().awsErrorDetails(AwsErrorDetails.builder().errorMessage("AccessDenied").build()).build(),
        )
        assertEquals("ECR error for orders-api: AccessDenied", assertThrows<RegistryException> { EcrImageRegistry(denied).recentTags(repo) }.message)
    }

    @Test
    fun `repository parsing`() {
        assertEquals(EcrImageRegistry.EcrRepository("123456789012", "team/orders-api"),
            EcrImageRegistry.EcrRepository.parse("123456789012.dkr.ecr.us-east-1.amazonaws.com/team/orders-api"))
        assertThrows<RegistryException> { EcrImageRegistry.EcrRepository.parse("ghcr.io/acme/orders-api") }
    }

    @Test
    fun `fake registry behaves like the real one`() {
        val fake = FakeImageRegistry()
            .push(repo, "main", "sha256:1", Instant.parse("2026-12-01T00:00:00Z"))
            .push(repo, "pr-42", "sha256:2", Instant.parse("2026-12-02T00:00:00Z"))
        assertEquals("sha256:2", fake.digest(repo, "pr-42"))
        assertNull(fake.digest(repo, "pr-1"))
        assertEquals(listOf("pr-42", "main"), fake.recentTags(repo).map { it.tag })
    }
}
