package dev.tidepool.server.web

import dev.tidepool.server.api.PodLogs
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.CreateEnvRequest
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.envs.ServiceRef
import dev.tidepool.server.support.Browser
import dev.tidepool.server.support.PostgresTestConfig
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
import java.io.OutputStream

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["tidepool.jobs.enabled=false", "tidepool.auth.mode=dev"])
@Import(PostgresTestConfig::class, LogsPageIT.Fakes::class)
@Tag("integration")
class LogsPageIT(@Value("\${local.server.port}") private val port: Int) {
    @TestConfiguration
    class Fakes {
        @Bean @Primary
        fun fakeLogs() = object : PodLogs {
            override fun tail(namespace: String, service: String, lines: Int) =
                if (service == "web") "line <1>\nlast of $lines\n" else throw EnvRequestException(EnvRequestException.Kind.NOT_FOUND, "No running pod for $service in $namespace")
            override fun follow(namespace: String, service: String, lines: Int, out: OutputStream) = out.write("live\n".toByteArray())
        }
    }

    @Autowired lateinit var envs: EnvService
    @Autowired lateinit var state: EnvState

    @Test
    fun `log page shows the tail, escapes it, and reports a missing pod`() {
        envs.create("asha", CreateEnvRequest(listOf(ServiceRef("web")), name = "logs-1"))
        state.saveRecipe("logs-1", Recipe(listOf(ServiceImage("web", "main", "sha256:w"), ServiceImage("orders-api", "main", "sha256:o")), null))
        val browser = Browser(port).login("asha")

        val page = browser.get("/envs/logs-1/logs/web?tail=1000").body()
        assertTrue(page.contains("line &lt;1&gt;") && page.contains("last of 1000"), page)
        assertTrue(page.contains("/envs/logs-1/logs/orders-api") && page.contains("""\/api\/v1\/envs\/logs-1\/logs\/web"""), page)

        assertTrue(browser.get("/envs/logs-1/logs/orders-api").body().contains("No running pod for orders-api in logs-1"))
        assertTrue(browser.get("/envs/nope/logs/web").body().contains("No Tidepool env named nope"))
        assertTrue(browser.get("/api/v1/envs/logs-1/logs/web?follow=true").body().contains("live"))
    }
}
