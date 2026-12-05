package dev.tidepool.server.integrations.github

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.kohsuke.github.GitHubBuilder
import java.time.Duration
import java.time.Instant

class BuildTrackerTest {

    private val t0 = Instant.parse("2026-12-05T10:00:00Z")

    private fun run(id: Long, title: String, status: String = "completed", conclusion: String? = "success") =
        RunInfo(id, title, status, conclusion, "https://github.com/acme/orders-api/actions/runs/$id", "ab12cd3", t0)

    private class FakeSource(val runs: List<RunInfo>, val jobs: Map<Long, List<JobInfo>> = emptyMap()) : BuildSource {
        override fun recentRuns(repo: String, workflow: String, limit: Int) = runs.take(limit)
        override fun jobs(repo: String, runId: Long) = jobs[runId].orEmpty()
    }

    private val steps = listOf(
        StepInfo(1, "Set up job", "completed", "success"),
        StepInfo(2, "Checkout", "completed", "success"),
        StepInfo(3, "Build image", "completed", "success"),
        StepInfo(4, "Push to ECR", "in_progress", null),
        StepInfo(5, "Post Checkout", "queued", null),
        StepInfo(6, "Post Set up", "queued", null),
        StepInfo(7, "Complete job", "queued", null),
    )

    @Test
    fun `finds the newest run whose name carries the tag, exactly`() {
        val tracker = BuildTracker(FakeSource(listOf(
            run(5, "build tidepool.tag=pr-420"),
            run(4, "build tidepool.tag=pr-42"),
            run(3, "build tidepool.tag=pr-42"),
        )))
        assertEquals(4, tracker.findRun("acme/orders-api", "build.yml", "pr-42")!!.id)
        assertNull(tracker.findRun("acme/orders-api", "build.yml", "pr-4"))
    }

    @Test
    fun `a branch run names the branch as is and matches its slug tag`() {
        val tracker = BuildTracker(FakeSource(listOf(run(6, "build tidepool.tag=feature/Cart_v2"), run(5, "build tidepool.tag=v1.4.0"))))
        assertEquals(6, tracker.findRun("acme/orders-api", "build.yml", "feature-cart_v2".let(::tagSlug))!!.id)
        assertEquals("feature-cart-v2", tracker.tagOf(tracker.runs("acme/orders-api", "build.yml").first()))
        assertEquals(5, tracker.findRun("acme/orders-api", "build.yml", "v1.4.0")!!.id)
    }

    @Test
    fun `in progress shows job, step and elapsed time`() {
        val r = run(7, "x tidepool.tag=pr-42", status = "in_progress", conclusion = null)
        val source = FakeSource(listOf(r), mapOf(7L to listOf(
            JobInfo("test", "completed", "success", t0, emptyList()),
            JobInfo("docker", "in_progress", null, t0, steps),
        )))
        val p = BuildTracker(source).progress("acme/orders-api", r, now = t0 + Duration.ofSeconds(192))
        assertEquals(BuildProgress.State.IN_PROGRESS, p.state)
        assertEquals("Build: job docker (step 4/7 \"Push to ECR\") · 3m12s", p.summary())
        assertEquals("https://github.com/acme/orders-api/actions/runs/7", p.url)
    }

    @Test
    fun `failed run names the job and step`() {
        val r = run(8, "tidepool.tag=pr-42", conclusion = "failure")
        val source = FakeSource(listOf(r), mapOf(8L to listOf(
            JobInfo("test", "completed", "failure", t0, listOf(StepInfo(1, "Set up job", "completed", "success"), StepInfo(2, "Unit tests", "completed", "failure"))),
            JobInfo("docker", "completed", "skipped", null, emptyList()),
        )))
        assertEquals("Build failed at job test, step 'Unit tests'", BuildTracker(source).progress("acme/orders-api", r).summary())
    }

    @Test
    fun `queued and succeeded`() {
        val tracker = BuildTracker(FakeSource(emptyList()))
        assertEquals("Build queued", tracker.progress("r", run(1, "t", "queued", null)).summary())
        assertEquals(BuildProgress.State.SUCCEEDED, tracker.progress("r", run(1, "t")).state)
        assertEquals("Build: starting", tracker.progress("r", run(1, "t", "in_progress", null)).summary())
    }

    @Test
    fun `hub4j source reads runs and jobs`() {
        FakeGitHubApi()
            .on("GET", "/repos/acme/orders-api", """{"id":1,"name":"orders-api","full_name":"acme/orders-api","owner":{"login":"acme","id":2},"url":"{base}/repos/acme/orders-api"}""")
            .on("GET", "/repos/acme/orders-api/actions/workflows/build.yml", """{"id":99,"name":"build","path":".github/workflows/build.yml","url":"{base}/repos/acme/orders-api/actions/workflows/99"}""")
            .on("GET", "/repos/acme/orders-api/actions/workflows/99/runs", """{"total_count":1,"workflow_runs":[
                {"id":7,"name":"build","display_title":"Add cart tidepool.tag=pr-42","status":"in_progress","conclusion":null,
                 "html_url":"https://github.com/acme/orders-api/actions/runs/7","head_sha":"ab12cd3","created_at":"2026-12-05T10:00:00Z",
                 "url":"{base}/repos/acme/orders-api/actions/runs/7"}]}""")
            .on("GET", "/repos/acme/orders-api/actions/runs/7", """{"id":7,"name":"build","status":"in_progress","url":"{base}/repos/acme/orders-api/actions/runs/7",
                 "jobs_url":"{base}/repos/acme/orders-api/actions/runs/7/jobs","head_sha":"ab12cd3","created_at":"2026-12-05T10:00:00Z"}""")
            .on("GET", "/repos/acme/orders-api/actions/runs/7/jobs", """{"total_count":1,"jobs":[
                {"id":70,"name":"docker","status":"in_progress","conclusion":null,"started_at":"2026-12-05T10:01:00Z",
                 "steps":[{"number":1,"name":"Set up job","status":"completed","conclusion":"success"},
                          {"number":2,"name":"Push to ECR","status":"in_progress","conclusion":null}]}]}""")
            .use { api ->
                val source = Hub4jBuildSource(GitHubBuilder().withEndpoint(api.url).build())
                val runs = source.recentRuns("acme/orders-api", "build.yml", 10)
                assertEquals(listOf(RunInfo(7, "Add cart tidepool.tag=pr-42", "in_progress", null,
                    "https://github.com/acme/orders-api/actions/runs/7", "ab12cd3", t0)), runs)
                val jobs = source.jobs("acme/orders-api", 7)
                assertEquals("docker", jobs.single().name)
                assertEquals(listOf(StepInfo(1, "Set up job", "completed", "success"), StepInfo(2, "Push to ECR", "in_progress", null)), jobs.single().steps)
                assertEquals(Instant.parse("2026-12-05T10:01:00Z"), jobs.single().startedAt)
            }
    }
}
