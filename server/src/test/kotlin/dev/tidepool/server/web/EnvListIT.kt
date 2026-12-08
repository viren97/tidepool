package dev.tidepool.server.web

import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.ServiceRef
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["tidepool.jobs.enabled=false", "tidepool.auth.mode=dev"])
@Import(PostgresTestConfig::class)
@Tag("integration")
class EnvListIT(@Value("\${local.server.port}") private val port: Int) {
    @Autowired lateinit var envs: EnvService

    @Test
    fun `lists all envs or only mine, and the table refreshes on its own`() {
        envs.create("pia", CreateEnvRequest(listOf(ServiceRef("web")), name = "pia-list", recreateMorning = true))
        envs.create("omar", CreateEnvRequest(listOf(ServiceRef("web")), name = "omar-list"))
        val browser = Browser(port).login("pia")

        val all = browser.get("/").body()
        assertTrue(all.contains("pia-list") && all.contains("omar-list"), all)
        assertTrue(all.contains("PENDING") && all.contains("@omar") && all.contains("recreate in the morning"))
        assertTrue(all.contains("hx-trigger=\"every 10s\""))

        val mine = browser.get("/envs/table?mine=").body()
        assertTrue(mine.contains("pia-list"))
        assertFalse(mine.contains("omar-list"))
        assertFalse(mine.contains("<html"), "the refresh returns only the table")
    }
}
