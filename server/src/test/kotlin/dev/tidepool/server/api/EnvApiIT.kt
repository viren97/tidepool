package dev.tidepool.server.api

import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.envs.CreateEnvParams
import dev.tidepool.server.envs.EnvState
import dev.tidepool.server.envs.Recipe
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRepository
import dev.tidepool.server.web.USER_HEADER
import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** `/api/v1/envs*` over HTTP with Postgres; jobs are only queued, not run (backlog E6). */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["tidepool.jobs.enabled=false", "tidepool.admins=ops", "tidepool.auth.mode=dev", "tidepool.auth.trust-user-header=true"],
)
@Import(PostgresTestConfig::class)
@Tag("integration")
class EnvApiIT(@Value("\${local.server.port}") private val port: Int) {

    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var state: EnvState
    @Autowired lateinit var steps: dev.tidepool.server.store.JobStepRepository
    @Autowired lateinit var events: dev.tidepool.server.store.EventRepository

    private val http = HttpClient.newHttpClient()

    private fun call(method: String, path: String, user: String? = "asha", body: String? = null): HttpResponse<String> {
        val req = HttpRequest.newBuilder(URI.create("http://localhost:$port/api/v1/envs$path"))
            .header("Content-Type", "application/json")
            .apply { user?.let { header(USER_HEADER, it) } }
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
            .build()
        return http.send(req, HttpResponse.BodyHandlers.ofString())
    }

    private fun HttpResponse<String>.detail() = Regex(""""detail":"((?:[^"\\]|\\.)*)"""").find(body())?.groupValues?.get(1)?.replace("\\\"", "\"")

    @Test
    fun `create with an auto name queues a CREATE job`() {
        val res = call("POST", "", "ravi", """{"services":[{"name":"orders-api","tag":"pr-42"},{"name":"web"}],"data":"seed","ttl":"48h"}""")
        assertEquals(202, res.statusCode(), res.body())
        assertTrue(res.body().contains(""""namespace":"ravi-orders-pr42""""), res.body())

        val job = jobs.findByNamespaceOrderByIdDesc("ravi-orders-pr42").single()
        assertEquals(JobKind.CREATE, job.kind)
        assertEquals("ravi", job.requestedBy)
        assertEquals("pr-42", CreateEnvParams.fromJson(job.params).services.first().tag)

        val env = call("GET", "/ravi-orders-pr42")
        assertEquals(200, env.statusCode())
        assertTrue(env.body().contains(""""status":"PENDING""""), env.body())
        assertTrue(env.body().contains(""""kind":"CREATE""""), env.body())

        val second = call("POST", "", "ravi", """{"services":[{"name":"orders-api","tag":"pr-42"}]}""")
        assertTrue(second.body().contains(""""namespace":"ravi-orders-pr42-2""""), second.body())
    }

    @Test
    fun `keep tonight skips one night and counts against the weekly limit`() {
        listOf("keep-a", "keep-b", "keep-c").forEachIndexed { i, ns -> call("POST", "", "own$i", """{"services":[{"name":"web"}],"name":"$ns"}""") }
        call("POST", "", "own9", """{"services":[{"name":"web"}],"name":"keep-on","schedule":"always-on"}""")

        val kept = call("POST", "/keep-a/keep", "kira")
        assertEquals(200, kept.statusCode(), kept.body())
        assertTrue(kept.body().contains("kept tonight by @kira") && kept.body().contains("1 of 2 keeps this week"), kept.body())
        assertTrue(call("GET", "/keep-a").body().contains(""""keepUntil":"20"""))
        assertTrue(call("POST", "/keep-a/keep", "kira").detail()!!.startsWith("keep-a is already kept until"))

        assertEquals(200, call("POST", "/keep-b/keep", "kira").statusCode())
        val third = call("POST", "/keep-c/keep", "kira")
        assertEquals(409, third.statusCode())
        assertEquals("You've used 2 of 2 keeps this week", third.detail())
        assertEquals(200, call("POST", "/keep-c/keep", "lena").statusCode())

        assertEquals("keep-on is on always-on, which never destroys envs at night", call("POST", "/keep-on/keep", "lena").detail())
    }

    @Test
    fun `retry requeues the failed last job from its failed step`() {
        call("POST", "", "rita", """{"services":[{"name":"web"}],"name":"retry-1"}""")
        assertEquals("Nothing to retry: retry-1's last job (CREATE) is QUEUED", call("POST", "/retry-1/retry", "rita").detail())

        val job = jobs.findByNamespaceOrderByIdDesc("retry-1").single()
        steps.saveAll(listOf("resolve" to "DONE", "images" to "DONE", "deploy" to "FAILED", "ready" to "PENDING").mapIndexed { i, (name, status) ->
            dev.tidepool.server.store.JobStepRecord(jobId = job.id!!, position = i + 1, name = name, status = dev.tidepool.server.store.StepStatus.valueOf(status))
        })
        jobs.save(job.copy(status = dev.tidepool.server.store.JobStatus.FAILED, attempts = 3, error = "deploy: boom", finishedAt = java.time.Instant.now()))

        val res = call("POST", "/retry-1/retry", "sid")
        assertEquals(202, res.statusCode(), res.body())
        val again = jobs.findById(job.id!!).get()
        assertEquals(dev.tidepool.server.store.JobStatus.QUEUED to 0, again.status to again.attempts)
        assertEquals(null, again.error)
        assertEquals(listOf("DONE", "DONE", "FAILED", "PENDING"), steps.findByJobIdOrderByPosition(job.id!!).map { it.status.name })
        assertEquals("retry-1: retrying CREATE from step deploy (by @sid)", events.findTop50ByNamespaceOrderByIdDesc("retry-1").first().message)
        assertEquals("Nothing to retry: retry-1's last job (CREATE) is QUEUED", call("POST", "/retry-1/retry", "sid").detail())
    }

    @Test
    fun `refusals carry the message from the error table`() {
        call("POST", "", "asha", """{"services":[{"name":"web"}],"name":"taken-1"}""")
        val taken = call("POST", "", "meera", """{"services":[{"name":"web"}],"name":"taken-1"}""")
        assertEquals(409, taken.statusCode())
        assertEquals("Namespace taken-1 already exists (owner @asha). Try taken-1-2 or pick another --name", taken.detail())

        val bad = call("POST", "", "asha", """{"services":[{"name":"web"}],"name":"Orders_PR42"}""")
        assertEquals(400, bad.statusCode())
        assertTrue(bad.detail()!!.startsWith("\"Orders_PR42\" isn't a valid namespace"), bad.detail())

        assertEquals("--ttl can be at most 168h", call("POST", "", "asha", """{"services":[{"name":"web"}],"ttl":"30d"}""").detail())
        assertEquals("--data must be empty or seed", call("POST", "", "asha", """{"services":[{"name":"web"}],"data":"prod"}""").detail())
        assertEquals("Name at least one service", call("POST", "", "asha", """{"services":[]}""").detail())

        val unknown = call("GET", "/taken-l")
        assertEquals(404, unknown.statusCode())
        assertEquals("No Tidepool env named taken-l. Did you mean taken-1?", unknown.detail())

        assertEquals(401, call("POST", "", user = null, body = """{"services":[{"name":"web"}]}""").statusCode())
    }

    @Test
    fun `extend, refresh and delete queue their jobs`() {
        call("POST", "", "kiran", """{"services":[{"name":"web"}],"name":"kiran-life"}""")

        assertEquals(202, call("POST", "/kiran-life/extend", "kiran", """{"ttl":"24h"}""").statusCode())
        assertEquals("\"soon\" isn't a duration: use minutes, hours or days like 30m, 24h, 7d",
            call("POST", "/kiran-life/extend", "kiran", """{"ttl":"soon"}""").detail())

        assertEquals("kiran-life hasn't finished its first deploy yet", call("POST", "/kiran-life/refresh", "kiran", "{}").detail())
        state.saveRecipe("kiran-life", Recipe(listOf(ServiceImage("web", "main", "sha256:w")), null))
        assertEquals(202, call("POST", "/kiran-life/refresh", "kiran", """{"resetData":true}""").statusCode())
        val refresh = jobs.findByNamespaceOrderByIdDesc("kiran-life").first()
        assertEquals(JobKind.REFRESH, refresh.kind)
        assertTrue(CreateEnvParams.fromJson(refresh.params).resetData)

        assertEquals("kiran-life is running, not asleep: use refresh", call("POST", "/kiran-life/recreate", "kiran", "{}").detail())
        state.setStatus("kiran-life", dev.tidepool.server.store.EnvStatus.SLEEPING_DESTROYED)
        assertEquals(202, call("POST", "/kiran-life/recreate", "kiran", """{"latest":true}""").statusCode())
        val recreate = jobs.findByNamespaceOrderByIdDesc("kiran-life").first()
        assertEquals(JobKind.RECREATE, recreate.kind)
        assertTrue(CreateEnvParams.fromJson(recreate.params).pinned.isEmpty())

        assertEquals(403, call("DELETE", "/kiran-life", "meera").statusCode())
        assertEquals(202, call("DELETE", "/kiran-life", "ops").statusCode())
        assertEquals(
            listOf(JobKind.DELETE, JobKind.RECREATE, JobKind.REFRESH, JobKind.EXTEND, JobKind.CREATE),
            jobs.findByNamespaceOrderByIdDesc("kiran-life").map { it.kind },
        )
    }

    @Test
    fun `list by owner`() {
        call("POST", "", "lena", """{"services":[{"name":"web"}],"name":"lena-one"}""")
        val mine = call("GET", "?owner=me", "lena")
        assertTrue(mine.body().contains("lena-one") && !mine.body().contains("kiran-life"), mine.body())
        assertTrue(call("GET", "?owner=lena", "kiran").body().contains("lena-one"))
    }

    @Test
    fun `events stream replays and then pushes`() {
        call("POST", "", "nina", """{"services":[{"name":"web"}],"name":"nina-sse"}""")
        val req = HttpRequest.newBuilder(URI.create("http://localhost:$port/api/v1/envs/nina-sse/events")).header("Accept", "text/event-stream").header(USER_HEADER, "nina").build()
        val lines = http.send(req, HttpResponse.BodyHandlers.ofLines()).body().iterator()
        fun nextEvent(): String {
            while (true) { val l = lines.next(); if (l.startsWith("event:")) return l.removePrefix("event:") }
        }
        assertEquals("created", nextEvent())
        state.event("nina-sse", "ready", "nina-sse ready")
        assertEquals("ready", nextEvent())
        assertEquals(404, call("GET", "/nina-ss/events").statusCode())
    }

    @Test
    fun `fourth env for one user is refused`() {
        listOf("quota-a", "quota-b", "quota-c").forEach {
            assertEquals(202, call("POST", "", "quinn", """{"services":[{"name":"web"}],"name":"$it"}""").statusCode())
        }
        val res = call("POST", "", "quinn", """{"services":[{"name":"web"}],"name":"quota-d"}""")
        assertEquals(409, res.statusCode())
        assertEquals("You have 3 envs (max 3): quota-a, quota-b, quota-c. Delete one with /tide down <ns>", res.detail())
    }
}
