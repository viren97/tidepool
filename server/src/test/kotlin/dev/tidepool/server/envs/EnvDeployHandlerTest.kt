package dev.tidepool.server.envs

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.DataMode
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.integrations.aws.FakeImageRegistry
import dev.tidepool.server.integrations.github.BuildSource
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.JobInfo
import dev.tidepool.server.integrations.github.RunInfo
import dev.tidepool.server.integrations.github.StepInfo
import dev.tidepool.server.jobs.StepWait
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.JobKind
import dev.tidepool.server.store.JobRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class EnvDeployHandlerTest {

    private val t0 = Instant.parse("2026-12-05T10:00:00Z")
    private var now = t0
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
    }

    private val tide = listOf("web", "orders-api", "payments-api").associateWith {
        TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$it.yaml")).readText())
    }
    private val files = TideFileSource { name, _ -> tide[name] }
    private fun image(svc: String) = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/$svc"

    private val registry = FakeImageRegistry()
        .push(image("web"), "main", "sha256:w")
        .push(image("payments-api"), "main", "sha256:p")
        .push(image("orders-api"), "main", "sha256:om", t0.minusSeconds(60))

    private val runs = mutableListOf<RunInfo>()
    private val jobs = mutableMapOf<Long, List<JobInfo>>()
    private val source = object : BuildSource {
        override fun recentRuns(repo: String, workflow: String, limit: Int) = runs.filter { it.url.contains(repo) }
        override fun jobs(repo: String, runId: Long) = jobs[runId].orEmpty()
    }

    private val dispatched = mutableListOf<String>()

    private class MemState(var env: EnvRecord) : EnvState {
        val statuses = mutableListOf<EnvStatus>()
        val events = mutableListOf<Pair<String, String>>()
        var recipe: Recipe? = null
        override fun env(namespace: String) = env
        override fun setStatus(namespace: String, status: EnvStatus, detail: String?) {
            env = env.copy(status = status, statusDetail = detail)
            if (statuses.lastOrNull() != status) statuses += status
        }
        override fun event(namespace: String, type: String, message: String) { events += type to message }
        override fun saveRecipe(namespace: String, recipe: Recipe) { this.recipe = recipe }
        override fun recipe(namespace: String) = recipe
        override fun setExpiry(namespace: String, expiresAt: Instant) { env = env.copy(expiresAt = expiresAt) }
        override fun markDeleted(namespace: String) { setStatus(namespace, EnvStatus.DELETED, null) }
        var awake: Instant? = null
        override fun wokeUp(namespace: String, at: Instant) { awake = at }
    }

    private val state = MemState(EnvRecord(namespace = "orders-pr-42", owner = "asha", schedule = "office-ist", expiresAt = t0.plusSeconds(86400), createdAt = t0))

    private val deployed = mutableListOf<DeployRequest>()
    private val resets = mutableListOf<String>()
    private val deployer = object : EnvDeployer {
        override fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit) {
            deployed += request
            listOf("namespace", "postgres", "orders-api").forEach { progress(DeployProgress(it, DeployProgress.State.STARTED)) }
        }
        override fun postgresPassword(namespace: String) = "pw"
        override fun resetData(namespace: String) { resets += namespace }
        override fun deleteNamespace(namespace: String) {}
        override fun annotate(namespace: String, annotations: Map<String, String>) {}
    }

    private val handler = EnvDeployHandler(JobKind.CREATE, files, registry, BuildTracker(source), { repo, _, tag -> dispatched += "$repo:$tag" },
        deployer, state, "tide.acme.dev", clock)

    private fun job(vararg services: RequestedService, build: Boolean = false, wait: Boolean = false, data: DataMode? = null) =
        JobRecord(id = 1, namespace = "orders-pr-42", kind = JobKind.CREATE, startedAt = t0,
            params = CreateEnvParams(services.toList(), data, build, wait).toJson())

    private fun runAll(job: JobRecord) = handler.steps(job).map { handler.run(job, it) }

    private fun run(id: Long, status: String, conclusion: String?) =
        RunInfo(id, "build tidepool.tag=pr-42", status, conclusion, "https://github.com/acme/orders-api/actions/runs/$id", "ab12cd3", t0)

    @Test
    fun `all images present deploys straight to ready`() {
        now = t0.plusSeconds(365)
        val details = runAll(job(RequestedService("web"), data = DataMode.EMPTY))

        assertEquals(listOf(EnvStatus.RESOLVING, EnvStatus.PROVISIONING, EnvStatus.DEPLOYING, EnvStatus.READY), state.statuses)
        assertEquals("payments-api:main, orders-api:main, web:main", details[0])
        assertEquals(
            listOf(ServiceImage("payments-api", "main", "sha256:p"), ServiceImage("orders-api", "main", "sha256:om"), ServiceImage("web", "main", "sha256:w")),
            state.recipe!!.services,
        )
        val req = deployed.single()
        assertEquals(mapOf("payments-api" to "sha256:p", "orders-api" to "sha256:om", "web" to "sha256:w"), req.digests)
        assertEquals(DataMode.EMPTY, req.infra.postgres!!.databases.first().data)
        assertEquals("pw", req.postgresPassword)
        assertEquals("https://orders-api-orders-pr-42.tide.acme.dev https://web-orders-pr-42.tide.acme.dev", details[2])
        assertEquals("ready" to "orders-pr-42 ready in 6m05s", state.events.last())
    }

    @Test
    fun `missing image with a running build waits and says where the build is`() {
        runs += run(7, "in_progress", null)
        jobs[7] = listOf(JobInfo("docker", "in_progress", null, t0, listOf(StepInfo(1, "Push to ECR", "in_progress", null))))
        val j = job(RequestedService("orders-api", "pr-42"))
        handler.run(j, "resolve")
        val wait = assertThrows<StepWait> { handler.run(j, "images") }
        assertEquals(Duration.ofSeconds(15), wait.retryIn)
        assertTrue(wait.detail.startsWith("orders-api:pr-42 Build: job docker (step 1/1 \"Push to ECR\")"), wait.detail)
        assertEquals(EnvStatus.WAITING_FOR_BUILD, state.env.status)

        assertThrows<StepWait> { handler.run(j, "images") }
        assertEquals(1, state.events.count { it.first == "waiting_for_build" })

        registry.push(image("orders-api"), "pr-42", "sha256:pr")
        runs[0] = run(7, "completed", "success")
        assertEquals("payments-api:main@sha256:p, orders-api:pr-42@sha256:pr", handler.run(j, "images"))
    }

    @Test
    fun `failed build fails the env with the run link`() {
        runs += run(8, "completed", "failure")
        jobs[8] = listOf(JobInfo("test", "completed", "failure", t0, listOf(StepInfo(2, "Unit tests", "completed", "failure"))))
        val e = assertThrows<EnvJobException> { handler.run(job(RequestedService("orders-api", "pr-42")), "images") }
        assertEquals("orders-api: Build failed at job test, step 'Unit tests' · https://github.com/acme/orders-api/actions/runs/8", e.message)
    }

    @Test
    fun `no image and no build`() {
        val e = assertThrows<EnvJobException> { handler.run(job(RequestedService("orders-api", "pr-99")), "images") }
        assertEquals("No image and no build for orders-api:pr-99. Retry with --build. Newest tags: main", e.message)
    }

    @Test
    fun `--build dispatches once and waits`() {
        val j = job(RequestedService("orders-api", "pr-42"), build = true)
        assertThrows<StepWait> { handler.run(j, "images") }
        assertThrows<StepWait> { handler.run(j, "images") }
        assertEquals(listOf("acme/orders-api:pr-42"), dispatched)
    }

    @Test
    fun `waiting stops at the build timeout`() {
        runs += run(7, "queued", null)
        now = t0.plus(Duration.ofMinutes(31))
        val e = assertThrows<EnvJobException> { handler.run(job(RequestedService("orders-api", "pr-42")), "images") }
        assertTrue(e.message!!.startsWith("Gave up waiting for builds after 30 min"), e.message)
    }

    @Test
    fun `newer build in progress warns, or waits with --wait`() {
        registry.push(image("orders-api"), "pr-42", "sha256:old")
        runs += run(9, "in_progress", null)
        handler.run(job(RequestedService("orders-api", "pr-42")), "images")
        assertEquals("warning", state.events.single().first)
        assertThrows<StepWait> { handler.run(job(RequestedService("orders-api", "pr-42"), wait = true), "images") }
    }

    @Test
    fun `unknown service and final failure`() {
        val e = assertThrows<EnvJobException> { handler.run(job(RequestedService("billing")), "resolve") }
        assertEquals("Unknown service \"billing\". See /tide services", e.message)
        state.setStatus("orders-pr-42", EnvStatus.DEPLOYING)
        handler.failed(job(RequestedService("web")), "orders-api readiness timeout")
        assertEquals(EnvStatus.FAILED, state.env.status)
        assertEquals("failed" to "orders-pr-42 failed at DEPLOYING: orders-api readiness timeout", state.events.last())
    }

    @Test
    fun `params round trip as json`() {
        val p = CreateEnvParams(listOf(RequestedService("web"), RequestedService("orders-api", "pr-42")), DataMode.SEED, build = true)
        assertEquals(p, CreateEnvParams.fromJson(p.toJson()))
    }

    private fun handler(kind: JobKind) = EnvDeployHandler(kind, files, registry, BuildTracker(source), { _, _, _ -> },
        deployer, state, "tide.acme.dev", clock)

    private fun runAll(kind: JobKind, params: CreateEnvParams): List<String?> {
        val h = handler(kind)
        val j = JobRecord(id = 2, namespace = "orders-pr-42", kind = kind, startedAt = t0, params = params.toJson())
        return h.steps(j).map { h.run(j, it) }
    }

    @Test
    fun `refresh picks up a moved tag, resets data on request and reports what changed`() {
        now = t0.plusSeconds(365)
        runAll(job(RequestedService("web")))
        state.statuses.clear()
        registry.push(image("web"), "main", "sha256:w2")

        val text = runAll(JobKind.REFRESH, state.recipe!!.refresh(emptyList(), resetData = true, build = false)).last()

        assertEquals("orders-pr-42 web → main@sha256:w2", text)
        assertEquals(listOf(EnvStatus.UPDATING, EnvStatus.READY), state.statuses)
        assertEquals(listOf("orders-pr-42"), resets)
        assertEquals("sha256:w2", deployed.last().digests["web"])
        assertEquals("refreshed" to text, state.events.last())
    }

    @Test
    fun `refresh with a new tag for one service`() {
        now = t0.plusSeconds(365)
        runAll(job(RequestedService("web")))
        registry.push(image("orders-api"), "pr-43", "sha256:o43")

        val params = state.recipe!!.refresh(listOf(RequestedService("orders-api", "pr-43")), resetData = false, build = false)
        val text = runAll(JobKind.REFRESH, params).last()

        assertEquals("orders-pr-42 orders-api → pr-43@sha256:o43", text)
        assertTrue(resets.isEmpty())
    }

    @Test
    fun `recreate uses the saved digests unless asked for the latest`() {
        now = t0.plusSeconds(365)
        runAll(job(RequestedService("web")))
        registry.push(image("web"), "main", "sha256:w2")

        runAll(JobKind.RECREATE, state.recipe!!.recreate(latest = false))
        assertEquals("sha256:w", deployed.last().digests["web"])
        assertEquals("recreated", state.events.last().first)
        assertEquals(now, state.awake)

        runAll(JobKind.RECREATE, state.recipe!!.recreate(latest = true))
        assertEquals("sha256:w2", deployed.last().digests["web"])
    }

    @Test
    fun `only deploy kinds are accepted`() {
        assertThrows<IllegalArgumentException> { handler(JobKind.EXTEND) }
    }
}
