package dev.tidepool.server.envs

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.server.deployer.Deployer
import dev.tidepool.server.deployer.DeployerSettings
import dev.tidepool.server.deployer.PostgresManifests
import dev.tidepool.server.integrations.aws.EcrImageRegistry
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.GitHubAppAuth
import dev.tidepool.server.integrations.github.GitHubAppCredentials
import dev.tidepool.server.integrations.github.GitHubProperties
import dev.tidepool.server.integrations.github.GitHubRepos
import dev.tidepool.server.integrations.github.GitHubTideFileSource
import dev.tidepool.server.integrations.github.Hub4jBuildSource
import dev.tidepool.server.store.EnvRecipeRepository
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EventRepository
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.KubernetesClientBuilder
import org.kohsuke.github.GitHub
import org.kohsuke.github.GitHubBuilder
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.ecr.EcrClient
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import java.security.SecureRandom
import java.util.Base64

/** `tidepool.*` (MVP.md §6.5 `values.yaml`). */
@ConfigurationProperties("tidepool")
data class TidepoolProperties(
    /** e.g. `tide.acme.dev`. */
    val baseDomain: String = "tide.localhost",
    val aws: Aws = Aws(),
) {
    data class Aws(val region: String = "ap-south-1")
}

/**
 * Wires the env jobs to the real clients (backlog E4b). Each client is built lazily by its library, so
 * the app starts without a cluster, AWS or GitHub: a job using one that isn't set up fails with its error.
 */
@Configuration(proxyBeanMethods = false)
class EnvConfig {

    @Bean(destroyMethod = "close")
    fun kubernetesClient(): KubernetesClient = KubernetesClientBuilder().build()

    @Bean(destroyMethod = "close")
    fun ecrClient(props: TidepoolProperties): EcrClient = EcrClient.builder().region(Region.of(props.aws.region)).build()

    @Bean
    fun imageRegistry(ecr: EcrClient): ImageRegistry = EcrImageRegistry(ecr)

    /** Authenticated as the GitHub App installation, or offline (every call fails) when the app isn't configured. */
    @Bean
    fun gitHub(props: GitHubProperties): GitHub =
        if (!props.configured) {
            GitHub.offline()
        } else {
            val auth = GitHubAppAuth(GitHubAppCredentials(props.appId, props.installationId, props.privateKey, props.apiUrl))
            GitHubBuilder().withEndpoint(props.apiUrl).withAuthorizationProvider(auth).build()
        }

    @Bean
    fun gitHubRepos(github: GitHub) = GitHubRepos(github)

    @Bean
    fun buildTracker(github: GitHub) = BuildTracker(Hub4jBuildSource(github))

    @Bean
    fun buildDispatcher(repos: GitHubRepos) = BuildDispatcher { repo, workflow, tag -> repos.dispatchBuild(repo, workflow, tag) }

    @Bean
    fun tideFileSource(props: GitHubProperties, repos: GitHubRepos): TideFileSource = GitHubTideFileSource(props.serviceRepos(), repos)

    @Bean
    fun envDeployer(client: KubernetesClient, props: TidepoolProperties): EnvDeployer = Fabric8EnvDeployer(client, DeployerSettings(props.baseDomain))

    @Bean
    fun envState(envs: EnvRepository, recipes: EnvRecipeRepository, events: EventRepository): EnvState = JdbcEnvState(envs, recipes, events)

    @Bean
    fun createEnvHandler(
        tideFiles: TideFileSource,
        registry: ImageRegistry,
        builds: BuildTracker,
        dispatcher: BuildDispatcher,
        deployer: EnvDeployer,
        state: EnvState,
        props: TidepoolProperties,
    ) = CreateEnvHandler(tideFiles, registry, builds, dispatcher, deployer, state, props.baseDomain)
}

/** [EnvDeployer] with the fabric8 [Deployer]. The Postgres password is kept in the env's own Secret. */
class Fabric8EnvDeployer(private val client: KubernetesClient, settings: DeployerSettings) : EnvDeployer {
    private val deployer = Deployer(client, settings)
    private val random = SecureRandom()

    override fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit) =
        deployer.deploy(request, progress)

    override fun postgresPassword(namespace: String): String {
        val existing = client.secrets().inNamespace(namespace).withName(PostgresManifests.SECRET).get()
            ?.data?.get(PostgresManifests.PASSWORD_KEY)
        if (existing != null) return Base64.getDecoder().decode(existing).decodeToString()
        return ByteArray(18).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }
}
