package dev.tidepool.server.web

import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.envs.ServiceRef
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.support.Browser
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["tidepool.jobs.enabled=false", "tidepool.auth.mode=dev"],
)
@Import(PostgresTestConfig::class)
@Tag("integration")
class EnvDetailIT(@Value("\${local.server.port}") private val port: Int) {
    @Autowired lateinit var envs: EnvService
    @Autowired lateinit var state: EnvState
    @Autowired lateinit var jobs: JobRepository

    @Test
    fun `detail page shows the env and its actions answer with a notice or the refusal`() {
        envs.create("asha", CreateEnvRequest(listOf(ServiceRef("web")), name = "det-1"))
        state.saveRecipe("det-1", Recipe(listOf(ServiceImage("web", "main", "sha256:abcdef0123456789abcdef")), null))

        val ben = Browser(port).login("ben")
        val page = ben.get("/envs/det-1").body()
        assertTrue(page.contains("PENDING") && page.contains("@asha") && page.contains("office-ist"), page)
        assertTrue(page.contains("/envs/det-1/logs/web") && page.contains("sha256:abcdef"), page)
        assertTrue(page.contains("det-1 requested by @asha: web"), page)
        assertFalse(page.contains("Delete det-1"), "only the owner or an admin sees Delete")
        assertTrue(ben.get("/envs/det-1/status").body().contains("id=\"status\""))

        val keep = ben.post("/envs/det-1/keep")
        assertEquals(302, keep.statusCode())
        assertTrue(ben.get("/envs/det-1").body().contains("det-1 kept tonight by @ben"))

        ben.post("/envs/det-1/delete")
        assertTrue(ben.get("/envs/det-1").body().contains("Only @asha or an admin can delete det-1"))

        ben.post("/envs/det-1/extend", mapOf("ttl" to "4h"))
        assertTrue(ben.get("/envs/det-1").body().contains("Extending by 4h"))
        assertEquals(JobKind.EXTEND, jobs.findByNamespaceOrderByIdDesc("det-1").first().kind)

        val asha = Browser(port).login("asha")
        assertTrue(asha.get("/envs/det-1").body().contains("Delete det-1"))
        assertTrue(asha.get("/envs/det-x").body().contains("No Tidepool env named det-x"))
    }
}
