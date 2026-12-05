package dev.tidepool.server.envs

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.integrations.aws.FakeImageRegistry
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildSource
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.JobInfo
import dev.tidepool.server.integrations.github.RunInfo
import dev.tidepool.server.jobs.JobRunner
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRepository
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.store.JobStatus
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import java.time.Instant
import java.time.temporal.ChronoUnit

/** A CREATE job end to end through the real Spring wiring and Postgres, with GitHub, ECR and the cluster faked (backlog E4b). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = ["tidepool.jobs.enabled=false", "tidepool.base-domain=tide.acme.dev"])
@Import(PostgresTestConfig::class, CreateEnvFlowIT.Fakes::class)
@Tag("integration")
class CreateEnvFlowIT @Autowired constructor(
    private val runner: JobRunner,
    private val envs: EnvRepository,
    private val jobs: JobRepository,
    private val events: EventRepository,
    private val state: EnvState,
    private val deployer: RecordingDeployer,
) {
    class RecordingDeployer : EnvDeployer {
        val requests = mutableListOf<DeployRequest>()
        override fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit) { requests += request }
        override fun postgresPassword(namespace: String) = "pw"
        override fun resetData(namespace: String) {}
        override fun deleteNamespace(namespace: String) {}
        override fun annotate(namespace: String, annotations: Map<String, String>) {}
    }

    @TestConfiguration
    class Fakes {
        private fun image(svc: String) = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/$svc"

        @Bean @Primary
        fun fakeRegistry(): ImageRegistry = FakeImageRegistry()
            .push(image("web"), "main", "sha256:w")
            .push(image("orders-api"), "main", "sha256:o")
            .push(image("payments-api"), "main", "sha256:p")

        @Bean @Primary
        fun fakeTideFiles(): TideFileSource {
            val files = listOf("web", "orders-api", "payments-api").associateWith {
                TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$it.yaml")).readText())
            }
            return TideFileSource { name, _ -> files[name] }
        }

        @Bean @Primary
        fun fakeBuilds() = BuildTracker(object : BuildSource {
            override fun recentRuns(repo: String, workflow: String, limit: Int) = emptyList<RunInfo>()
            override fun jobs(repo: String, runId: Long) = emptyList<JobInfo>()
        })

        @Bean @Primary
        fun recordingDeployer() = RecordingDeployer()
    }

    @Test
    fun `a create job takes an env from PENDING to READY`() {
        envs.save(EnvRecord(namespace = "flow-1", owner = "asha", schedule = "office-ist", expiresAt = Instant.now().plus(1, ChronoUnit.DAYS)))
        val job = jobs.save(JobRecord(namespace = "flow-1", kind = JobKind.CREATE, params = CreateEnvParams(listOf(RequestedService("web"))).toJson()))

        runner.runOnce()

        assertEquals(JobStatus.SUCCEEDED, jobs.findById(job.id!!).get().status)
        assertEquals(EnvStatus.READY, envs.findById("flow-1").get().status)
        assertEquals(
            listOf(ServiceImage("payments-api", "main", "sha256:p"), ServiceImage("orders-api", "main", "sha256:o"), ServiceImage("web", "main", "sha256:w")),
            state.recipe("flow-1")!!.services,
        )
        assertEquals(null, state.recipe("flow-1")!!.data)
        assertEquals("flow-1", deployer.requests.single().meta.namespace)
        assertEquals(listOf("ready"), events.findByNamespaceAndIdGreaterThanOrderById("flow-1", 0).map { it.type })
    }
}
