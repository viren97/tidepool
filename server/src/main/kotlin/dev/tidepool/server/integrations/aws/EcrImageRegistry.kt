package dev.tidepool.server.integrations.aws

import software.amazon.awssdk.services.ecr.EcrClient
import software.amazon.awssdk.services.ecr.model.DescribeImagesRequest
import software.amazon.awssdk.services.ecr.model.EcrException
import software.amazon.awssdk.services.ecr.model.ImageIdentifier
import software.amazon.awssdk.services.ecr.model.ImageNotFoundException
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException
import software.amazon.awssdk.services.ecr.model.TagStatus

/** ECR through `ecr:DescribeImages` (MVP.md §2, §4.2). Needs only ECR read permissions (Pod Identity). */
class EcrImageRegistry(private val ecr: EcrClient) : ImageRegistry {

    /** `<acct>.dkr.ecr.<region>.amazonaws.com/<name>` split into the registry id (account) and repository name. */
    data class EcrRepository(val registryId: String, val name: String) {
        companion object {
            private val format = Regex("""(\d{12})\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com(?:\.cn)?/(.+)""")

            fun parse(image: String): EcrRepository {
                val m = format.matchEntire(image)
                    ?: throw RegistryException("$image isn't an ECR repository (<account>.dkr.ecr.<region>.amazonaws.com/<name>)")
                return EcrRepository(m.groupValues[1], m.groupValues[2])
            }
        }
    }

    override fun digest(repository: String, tag: String): String? {
        val repo = EcrRepository.parse(repository)
        return call(repo) {
            try {
                ecr.describeImages(
                    DescribeImagesRequest.builder()
                        .registryId(repo.registryId)
                        .repositoryName(repo.name)
                        .imageIds(ImageIdentifier.builder().imageTag(tag).build())
                        .build(),
                ).imageDetails().firstOrNull()?.imageDigest()
            } catch (e: ImageNotFoundException) {
                null
            }
        }
    }

    override fun recentTags(repository: String, limit: Int): List<ImageTag> {
        val repo = EcrRepository.parse(repository)
        return call(repo) {
            ecr.describeImagesPaginator(
                DescribeImagesRequest.builder()
                    .registryId(repo.registryId)
                    .repositoryName(repo.name)
                    .filter { it.tagStatus(TagStatus.TAGGED) }
                    .build(),
            ).imageDetails()
                .sortedByDescending { it.imagePushedAt() }
                .flatMap { d -> d.imageTags().sorted().map { ImageTag(it, d.imageDigest(), d.imagePushedAt()) } }
                .take(limit)
        }
    }

    private fun <T> call(repo: EcrRepository, block: () -> T): T = try {
        block()
    } catch (e: RepositoryNotFoundException) {
        throw RegistryException("No ECR repository ${repo.name} in account ${repo.registryId}", e)
    } catch (e: ImageNotFoundException) {
        throw e
    } catch (e: EcrException) {
        throw RegistryException("ECR error for ${repo.name}: ${e.awsErrorDetails()?.errorMessage() ?: e.message}", e)
    }
}
