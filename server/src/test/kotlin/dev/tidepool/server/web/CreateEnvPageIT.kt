package dev.tidepool.server.web

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.envs.CreateEnvParams
import dev.tidepool.server.integrations.aws.FakeImageRegistry
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildSource
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.JobInfo
import dev.tidepool.server.integrations.github.RunInfo
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.support.Browser
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import java.time.Instant

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["tidepool.jobs.enabled=false", "tidepool.auth.mode=dev", "tidepool.github.services=acme/web,acme/orders-api"],
)
@Import(PostgresTestConfig::class, CreateEnvPageIT.Fakes::class)
@Tag("integration")
class CreateEnvPageIT(@Value("\${local.server.port}") private val port: Int) {
    @TestConfiguration
    class Fakes {
        private val t0 = Instant.parse("2026-12-08T09:00:00Z")

        @Bean @Primary
        fun fakeTideFiles(): TideFileSource {
            val files = listOf("web", "orders-api").associateWith {
                TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$it.yaml")).readText())
            }
            return TideFileSource { name, _ -> files[name] }
        }

        @Bean @Primary
        fun fakeRegistry(): ImageRegistry = FakeImageRegistry()
            .push("<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api", "main", "sha256:m", t0)
            .push("<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api", "pr-42", "sha256:p", t0.plusSeconds(60))

        @Bean @Primary
        fun fakeBuilds() = BuildTracker(object : BuildSource {
            override fun recentRuns(repo: String, workflow: String, limit: Int) = if (repo != "acme/orders-api") emptyList() else listOf(
                RunInfo(9, "build tidepool.tag=pr-43", "in_progress", null, "https://github.com/acme/orders-api/actions/runs/9", "cc", t0),
                RunInfo(8, "build tidepool.tag=pr-42", "completed", "success", "https://github.com/acme/orders-api/actions/runs/8", "bb", t0),
            )
            override fun jobs(repo: String, runId: Long) = emptyList<JobInfo>()
        })
    }

    @Autowired lateinit var envs: EnvRepository
    @Autowired lateinit var jobs: JobRepository

    @Test
    fun `form lists services, suggests tags with build state, and creates the env`() {
        val browser = Browser(port).login("rhea")
        val form = browser.get("/envs/new").body()
        assertTrue(form.contains("orders-api") && form.contains("needs payments-api, postgres, kafka, redis"), form)
        assertTrue(form.contains("office-ist"))

        val tags = browser.get("/envs/new/tags?svc=orders-api").body()
        assertTrue(tags.contains("pr-43") && tags.contains("building"), tags)
        assertTrue(tags.contains("pr-42") && tags.contains("built") && tags.contains("actions/runs/8"), tags)

        val res = browser.post("/envs", mapOf("svc.orders-api" to "on", "tag.orders-api" to "pr-42", "name" to "rhea-form", "ttl" to "48h",
            "data" to "seed", "schedule" to "always-on", "recreateMorning" to "on"))
        assertEquals(302, res.statusCode())
        assertTrue(res.headers().firstValue("Location").get().endsWith("/envs/rhea-form"))
        val env = envs.findById("rhea-form").get()
        assertEquals("always-on", env.schedule)
        assertTrue(env.recreateMorning)
        val params = CreateEnvParams.fromJson(jobs.findByNamespaceOrderByIdDesc("rhea-form").single().params)
        assertEquals("pr-42", params.services.single().tag)

        val again = browser.post("/envs", mapOf("svc.orders-api" to "on", "name" to "rhea-form"))
        assertEquals(200, again.statusCode())
        assertTrue(again.body().contains("Namespace rhea-form already exists (owner @rhea)"), again.body())
    }
}
