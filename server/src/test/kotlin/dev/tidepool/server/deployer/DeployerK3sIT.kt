package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.InfraMerger
import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.tide.GitHubSource
import dev.tidepool.core.tide.KafkaRequirement
import dev.tidepool.core.tide.PostgresRequirement
import dev.tidepool.core.tide.RedisRequirement
import dev.tidepool.core.tide.Requirements
import dev.tidepool.core.tide.TideFile
import io.fabric8.kubernetes.client.Config
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.KubernetesClientBuilder
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant

/**
 * Deploys real envs into k3s (backlog C10): real server-side apply, real readiness, two namespaces side
 * by side (MVP.md §1 #2). Needs Docker, so it runs in CI (`./gradlew integrationTest`).
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeployerK3sIT {

    private val k3s = K3sContainer(DockerImageName.parse("rancher/k3s:v1.31.4-k3s1"))
    private lateinit var client: KubernetesClient

    @BeforeAll
    fun start() {
        k3s.start()
        client = KubernetesClientBuilder().withConfig(Config.fromKubeconfig(k3s.kubeConfigYaml)).build()
    }

    @AfterAll
    fun stop() {
        if (::client.isInitialized) client.close()
        k3s.stop()
    }

    /** A public image pinned by digest, standing in for a service image from ECR. */
    private val whoami = ResolvedService(
        name = "whoami",
        tag = "v1.10.4",
        tide = TideFile(
            service = "whoami",
            image = "docker.io/traefik/whoami",
            github = GitHubSource("acme/whoami"),
            port = 80,
            health = "/health",
            expose = true,
            requires = Requirements(
                postgres = PostgresRequirement(database = "whoami"),
                kafka = KafkaRequirement(listOf("events")),
                redis = RedisRequirement(),
            ),
            env = mapOf("DATABASE_URL" to "{{ postgres.url }}", "SELF" to "{{ services.whoami.url }}"),
        ),
        requested = true,
    )
    private val digest = "sha256:1699d99cb4b9acc17f74ca670b3d8d0b7ba27c948b3445f0593b58ebece92f04"

    private fun request(ns: String) = DeployRequest(
        meta = EnvMeta(ns, "asha", Instant.now().plus(Duration.ofHours(24)), listOf(ServiceImage("whoami", "v1.10.4", digest)), "office-ist"),
        services = listOf(whoami),
        infra = InfraMerger.merge(listOf(whoami)),
        digests = mapOf("whoami" to digest),
        postgresPassword = "test-only",
    )

    @Test
    fun `two envs deploy side by side and reach ready`() {
        val deployer = Deployer(client, DeployerSettings(baseDomain = "tide.example.test", readyTimeout = Duration.ofMinutes(4)))
        val steps = mutableListOf<String>()
        listOf("smoke-1", "smoke-2").forEach { ns ->
            deployer.deploy(request(ns)) { if (it.state == DeployProgress.State.DONE) steps += "$ns/${it.step}" }
        }

        val expected = listOf("namespace", "postgres", "kafka", "redis", "whoami", "routes")
        assertEquals(expected.map { "smoke-1/$it" } + expected.map { "smoke-2/$it" }, steps)
        listOf("smoke-1", "smoke-2").forEach { ns ->
            val dep = client.apps().deployments().inNamespace(ns).withName("whoami").get()
            assertEquals(1, dep.status.readyReplicas)
            val env = dep.spec.template.spec.containers.single().env.associate { it.name to it.value }
            assertEquals("postgresql://postgres.$ns.svc:5432/whoami", env["DATABASE_URL"])
            assertEquals("https://whoami-$ns.tide.example.test", env["SELF"])
        }
        val managed = client.namespaces().withLabel("app.kubernetes.io/managed-by", "tidepool").list().items.map { it.metadata.name }
        assertTrue(managed.containsAll(listOf("smoke-1", "smoke-2")))

        // Server-side apply again over live objects changes nothing and doesn't fail.
        deployer.deploy(request("smoke-1"))
    }
}
