package dev.tidepool.server.slack

import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.schedule.ScheduleProperties
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.support.PostgresTestConfig
import dev.tidepool.server.web.CreateEnvPageIT
import dev.tidepool.server.web.Formats
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.time.ZoneId

/** `/tide services`, `images`, `builds`, `schedule` and the requester's timezone (backlog G6b); GitHub and ECR faked. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["tidepool.jobs.enabled=false", "tidepool.github.services=acme/web,acme/orders-api"],
)
@Import(PostgresTestConfig::class, CreateEnvPageIT.Fakes::class)
@Tag("integration")
class SlackCatalogCommandsIT @Autowired constructor(
    private val envs: EnvService,
    private val repo: EnvRepository,
    catalog: ServiceCatalog,
    schedules: ScheduleProperties,
) {
    private val slack = FakeSlack()
    private val format = SlackFormat(Formats(), "https://tidepool.tide.acme.dev")
    private val commands = TideCommands(envs, slack, format, TideActions(envs, format), catalog, schedules.toSettings())
    private val ivy = SlackCaller("U-ivy", "ivy", "ivy@acme.com", ZoneId.of("Asia/Kolkata"))
    private fun run(text: String, who: SlackCaller = ivy) = commands.handle(who, "C1", text).text

    @Test
    fun `services, images and builds`() {
        val services = run("services")
        assertTrue(services.contains("*orders-api* (acme/orders-api) needs payments-api, postgres, kafka, redis") && services.contains("*web* (acme/web)"), services)

        val images = run("images orders-api")
        assertTrue(images.startsWith("`pr-42` "), images)
        assertTrue(images.contains("<https://github.com/acme/orders-api/actions/runs/8|build>") && images.contains("`main` "), images)

        val builds = run("builds orders-api")
        assertTrue(builds.contains("🔨 `pr-43` in_progress") && builds.contains("✅ `pr-42` success") && builds.contains("|run 8>"), builds)
        assertEquals("Unknown service \"order-api\". Did you mean \"orders-api\"? See /tide services", run("images order-api"))
    }

    @Test
    fun `schedule lists, shows and changes, and up stores the requester's timezone`() {
        val list = run("schedule")
        assertTrue(list.contains("`office-ist` (default) Asia/Kolkata, MON,TUE,WED,THU,FRI 09:00–20:00") && list.contains("`always-on` never destroyed at night"), list)

        run("up web --name sched-1")
        assertEquals("Asia/Kolkata", repo.findById("sched-1").get().ownerTz)
        val shown = run("schedule sched-1")
        assertTrue(shown.startsWith("*sched-1* is on `office-ist`") && shown.contains("IST") && shown.endsWith("Recreate in the morning: off"), shown)

        assertEquals("Only @ivy or an admin can change sched-1's schedule", run("schedule sched-1 --set always-on", SlackCaller("U-jo", "jo", "jo@acme.com", null)))
        assertTrue(run("schedule sched-1 --set nightly").startsWith("Unknown schedule \"nightly\""))
        assertEquals("*sched-1* is on `always-on`; not destroyed by the schedule before its TTL. Recreate in the morning: on",
            run("schedule sched-1 --set always-on --recreate-morning on"))
        assertTrue(repo.findById("sched-1").get().recreateMorning)
    }
}
