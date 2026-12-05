package dev.tidepool.server.api

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.integrations.aws.FakeImageRegistry
import dev.tidepool.server.integrations.github.BuildSource
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.JobInfo
import dev.tidepool.server.integrations.github.RunInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class ServiceCatalogTest {
    private val t0 = Instant.parse("2026-12-07T10:00:00Z")
    private val tide = listOf("web", "orders-api", "payments-api").associateWith {
        TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$it.yaml")).readText())
    }
    private val repos = mapOf("orders-api" to "acme/orders-api", "web" to "acme/web", "billing" to "acme/billing")
    private val files = TideFileSource { name, _ -> if (name == "billing") error("Can't read GitHub repo acme/billing") else tide[name] }
    private val registry = FakeImageRegistry()
        .push("<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api", "main", "sha256:m", t0)
        .push("<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api", "pr-42", "sha256:p", t0.plusSeconds(60))

    private fun run(id: Long, title: String, status: String = "completed", conclusion: String? = "success") =
        RunInfo(id, title, status, conclusion, "https://github.com/acme/orders-api/actions/runs/$id", "ab12cd$id", t0.plusSeconds(id))

    private val runs = listOf(
        run(3, "build tidepool.tag=pr-42", "in_progress", null),
        run(2, "build tidepool.tag=main"),
        run(1, "build tidepool.tag=pr-42"),
        run(0, "nightly"),
    )
    private val tracker = BuildTracker(object : BuildSource {
        override fun recentRuns(repo: String, workflow: String, limit: Int) = if (repo == "acme/orders-api") runs else emptyList()
        override fun jobs(repo: String, runId: Long) = emptyList<JobInfo>()
    })
    private val catalog = ServiceCatalog(repos, files, registry, tracker)

    @Test
    fun `services list what each requires, and say when a tide yaml can't be read`() {
        assertEquals(
            listOf(
                ServiceSummary("billing", "acme/billing", emptyList(), false, "Can't read GitHub repo acme/billing"),
                ServiceSummary("orders-api", "acme/orders-api", listOf("payments-api", "postgres", "kafka", "redis"), true),
                ServiceSummary("web", "acme/web", tide["web"]!!.requires.services, true),
            ),
            catalog.services(),
        )
    }

    @Test
    fun `images are newest first with the run that built them`() {
        assertEquals(
            listOf(
                ImageView("pr-42", "sha256:p", t0.plusSeconds(60), "https://github.com/acme/orders-api/actions/runs/3"),
                ImageView("main", "sha256:m", t0, "https://github.com/acme/orders-api/actions/runs/2"),
            ),
            catalog.images("orders-api"),
        )
        assertEquals(1, catalog.images("orders-api", limit = 1).size)
    }

    @Test
    fun `builds filter by ref`() {
        assertEquals(listOf(3L, 1L), catalog.builds("orders-api", "pr-42").map { it.id })
        assertEquals(listOf("pr-42", "main", "pr-42", null), catalog.builds("orders-api").map { it.tag })
        assertEquals("in_progress", catalog.builds("orders-api", "pr-42").first().status)
    }

    @Test
    fun `unknown services get a suggestion`() {
        val e = assertThrows<EnvRequestException> { catalog.images("orders-ap") }
        assertEquals("Unknown service \"orders-ap\". Did you mean \"orders-api\"? See /tide services", e.message)
        assertEquals(EnvRequestException.Kind.NOT_FOUND, e.kind)
    }
}
