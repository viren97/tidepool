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
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.schedule.JdbcOffHoursStore
import dev.tidepool.server.schedule.OffHoursScheduler
import dev.tidepool.server.schedule.ScheduleProperties
import dev.tidepool.server.jobs.JobProperties
import dev.tidepool.server.api.Fabric8PodLogs
import dev.tidepool.server.api.PodLogs
import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStepRepository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionTemplate
import dev.tidepool.server.deployer.TideLabels
import io.fabric8.kubernetes.api.model.DeletionPropagation
import java.time.Duration
import java.util.concurrent.TimeUnit
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.KubernetesClientBuilder
import org.kohsuke.github.GitHub
import org.kohsuke.github.GitHubBuilder
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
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
    val defaults: Defaults = Defaults(),
    /** Slack handles (without `@`) who may act on anyone's env, e.g. `down` (MVP.md §8). */
    val admins: Set<String> = emptySet(),
    /** `http` only where nothing terminates TLS in front of Traefik (the local k3d setup). */
    val urlScheme: String = "https",
    /** Where Traefik runs; env NetworkPolicies let only it in (k3s: `kube-system`). */
    val traefikNamespace: String = "traefik",
) {
    data class Aws(val region: String = "ap-south-1")

    /** MVP.md §6.5 `defaults`. */
    data class Defaults(
        val ttl: Duration = Duration.ofHours(24),
        val maxTtl: Duration = Duration.ofHours(168),
        val maxEnvsPerUser: Int = 3,
        val maxEnvs: Int = 30,
    )
}

/**
 * Wires the env jobs to the real clients (backlog E4b). Each client is built lazily by its library, so
 * the app starts without a cluster, AWS or GitHub: a job using one that isn't set up fails with its error.
 */
@Configuration(proxyBeanMethods = false)
class EnvConfig {

    @Bean(destroyMethod = "close")
    fun kubernetesClient(): KubernetesClient = KubernetesClientBuilder().build()

    @NotLocal
    @Bean(destroyMethod = "close")
    fun ecrClient(props: TidepoolProperties): EcrClient = EcrClient.builder().region(Region.of(props.aws.region)).build()

    @NotLocal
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

    @NotLocal
    @Bean
    fun buildTracker(github: GitHub) = BuildTracker(Hub4jBuildSource(github))

    @NotLocal
    @Bean
    fun buildDispatcher(repos: GitHubRepos) = BuildDispatcher { repo, workflow, tag -> repos.dispatchBuild(repo, workflow, tag) }

    @NotLocal
    @Bean
    fun tideFileSource(props: GitHubProperties, repos: GitHubRepos): TideFileSource = GitHubTideFileSource(props.serviceRepos(), repos)

    @Bean
    fun envDeployer(client: KubernetesClient, props: TidepoolProperties): EnvDeployer = Fabric8EnvDeployer(client, DeployerSettings(props.baseDomain, traefikNamespace = props.traefikNamespace, urlScheme = props.urlScheme))

    @Bean
    fun envState(envs: EnvRepository, recipes: EnvRecipeRepository, events: EventRepository, publisher: ApplicationEventPublisher): EnvState =
        JdbcEnvState(envs, recipes, events, publisher)

    @Bean
    fun offHoursScheduler(envs: EnvRepository, jobs: JobRepository, events: EventRepository, state: EnvState, schedules: ScheduleProperties, jobProps: JobProperties) =
        OffHoursScheduler(JdbcOffHoursStore(envs, jobs, events), state, schedules.toSettings(), jobProps)

    @Bean
    fun sleepEnvHandler(state: EnvState, deployer: EnvDeployer) = SleepEnvHandler(state, deployer)

    @Bean
    fun reconciler(client: KubernetesClient, envs: EnvRepository, state: EnvState, jobProps: JobProperties) =
        Reconciler(Fabric8ManagedNamespaces(client), { envs.findByStatusNotOrderByCreatedAt() }, state, jobProps)

    @Bean
    fun ttlReaper(envs: EnvRepository, jobs: JobRepository, events: EventRepository, state: EnvState, jobProps: JobProperties) =
        TtlReaper(JdbcReaperStore(envs, jobs, events), state, jobProps)

    @Bean
    fun envEventBus(events: EventRepository) = EnvEventBus(EventRepositoryHistory(events))

    @NotLocal
    @Bean
    fun serviceCatalog(props: GitHubProperties, tideFiles: TideFileSource, registry: ImageRegistry, builds: BuildTracker) =
        ServiceCatalog(props.serviceRepos(), tideFiles, registry, builds)

    @Bean
    fun podLogs(client: KubernetesClient): PodLogs = Fabric8PodLogs(client)

    @Bean
    fun envService(
        envs: EnvRepository,
        jobs: JobRepository,
        steps: JobStepRepository,
        state: EnvState,
        tx: PlatformTransactionManager,
        props: TidepoolProperties,
        schedules: ScheduleProperties,
        events: EventRepository,
    ) = EnvService(envs, jobs, steps, state, TransactionTemplate(tx), props, schedules.toSettings(), events)

    @Bean
    fun extendEnvHandler(state: EnvState, deployer: EnvDeployer, props: TidepoolProperties) =
        ExtendEnvHandler(state, deployer, props.defaults.maxTtl)

    @Bean
    fun deleteEnvHandler(state: EnvState, deployer: EnvDeployer) = DeleteEnvHandler(state, deployer)

    @Bean
    fun refreshEnvHandler(
        tideFiles: TideFileSource,
        registry: ImageRegistry,
        builds: BuildTracker,
        dispatcher: BuildDispatcher,
        deployer: EnvDeployer,
        state: EnvState,
        props: TidepoolProperties,
    ) = EnvDeployHandler(JobKind.REFRESH, tideFiles, registry, builds, dispatcher, deployer, state, props.baseDomain, urlScheme = props.urlScheme)

    @Bean
    fun recreateEnvHandler(
        tideFiles: TideFileSource,
        registry: ImageRegistry,
        builds: BuildTracker,
        dispatcher: BuildDispatcher,
        deployer: EnvDeployer,
        state: EnvState,
        props: TidepoolProperties,
    ) = EnvDeployHandler(JobKind.RECREATE, tideFiles, registry, builds, dispatcher, deployer, state, props.baseDomain, urlScheme = props.urlScheme)

    @Bean
    fun createEnvHandler(
        tideFiles: TideFileSource,
        registry: ImageRegistry,
        builds: BuildTracker,
        dispatcher: BuildDispatcher,
        deployer: EnvDeployer,
        state: EnvState,
        props: TidepoolProperties,
    ) = EnvDeployHandler(JobKind.CREATE, tideFiles, registry, builds, dispatcher, deployer, state, props.baseDomain, urlScheme = props.urlScheme)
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

    /** Postgres keeps its data on the StatefulSet's volume: remove both; the next deploy re-creates them empty. */
    override fun resetData(namespace: String) {
        client.apps().statefulSets().inNamespace(namespace).withName(PostgresManifests.NAME)
            .withPropagationPolicy(DeletionPropagation.FOREGROUND).withTimeout(2, TimeUnit.MINUTES).delete()
        client.persistentVolumeClaims().inNamespace(namespace).withLabel(TideLabels.MANAGED_BY, TideLabels.MANAGED_BY_VALUE).delete()
    }

    override fun deleteNamespace(namespace: String) {
        val ns = client.namespaces().withName(namespace).get() ?: return
        require(ns.metadata.labels?.get(TideLabels.MANAGED_BY) == TideLabels.MANAGED_BY_VALUE) {
            "Namespace $namespace wasn't created by Tidepool; not deleting it"
        }
        client.namespaces().withName(namespace).withTimeout(5, TimeUnit.MINUTES).delete()
    }

    override fun annotate(namespace: String, annotations: Map<String, String>) {
        client.namespaces().withName(namespace).edit { ns -> ns.also { it.metadata.annotations = (it.metadata.annotations ?: emptyMap()) + annotations } }
    }
}

/** On the beans that `tidepool.local.enabled` replaces with local ones (`LocalConfig`): ECR, GitHub builds, tide.yaml from GitHub. */
@ConditionalOnProperty(name = ["tidepool.local.enabled"], havingValue = "false", matchIfMissing = true)
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class NotLocal
