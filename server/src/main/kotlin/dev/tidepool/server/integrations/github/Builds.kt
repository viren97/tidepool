package dev.tidepool.server.integrations.github

import java.time.Duration
import java.time.Instant

/** A workflow run as Tidepool needs it. [title] is the run name, which carries `tidepool.tag=<tag>` (MVP.md §4.1). */
data class RunInfo(
    val id: Long,
    val title: String,
    val status: String,
    val conclusion: String?,
    val url: String,
    val headSha: String,
    val createdAt: Instant,
)

data class StepInfo(val number: Int, val name: String, val status: String, val conclusion: String?)

data class JobInfo(
    val name: String,
    val status: String,
    val conclusion: String?,
    val startedAt: Instant?,
    val steps: List<StepInfo>,
)

/** Reads runs and jobs from GitHub. The server uses hub4j ([Hub4jBuildSource]); tests use fakes. */
interface BuildSource {
    /** Newest first. */
    fun recentRuns(repo: String, workflow: String, limit: Int): List<RunInfo>
    fun jobs(repo: String, runId: Long): List<JobInfo>
}

/** Where a build stands, for `WAITING_FOR_BUILD` and the thread message (MVP.md §4.2, §7). */
data class BuildProgress(
    val runId: Long,
    val url: String,
    val state: State,
    val headSha: String,
    /** The job that is running, or that failed. */
    val job: String? = null,
    val stepNumber: Int? = null,
    val stepCount: Int? = null,
    val stepName: String? = null,
    /** How long [job] has been running. */
    val elapsed: Duration? = null,
) {
    enum class State { QUEUED, IN_PROGRESS, SUCCEEDED, FAILED }

    /** One line for Slack and the UI. */
    fun summary(): String = when (state) {
        State.QUEUED -> "Build queued"
        State.IN_PROGRESS -> buildString {
            append("Build: ")
            if (job == null) append("starting") else {
                append("job ").append(job)
                if (stepNumber != null) append(" (step $stepNumber/$stepCount \"$stepName\")")
            }
            elapsed?.let { append(" · ").append(format(it)) }
        }
        State.SUCCEEDED -> "Build succeeded"
        State.FAILED -> if (job == null) "Build failed" else "Build failed at job $job" + (stepName?.let { ", step '$it'" } ?: "")
    }

    private fun format(d: Duration) = "${d.toMinutes()}m${"%02d".format(d.toSecondsPart())}s"
}

/** Finds the run that builds an image tag and reads its progress (backlog D3). */
class BuildTracker(private val source: BuildSource, private val lookback: Int = 50) {

    /** The newest run whose name carries `tidepool.tag=<tag>` (the reusable workflow sets it), or null. */
    fun findRun(repo: String, workflow: String, tag: String): RunInfo? =
        source.recentRuns(repo, workflow, lookback).firstOrNull { tagOf(it) == tag }

    /** Recent runs, newest first, only those building [tag] when it's given (`/tide builds <svc> --ref`). */
    fun runs(repo: String, workflow: String, tag: String? = null, limit: Int = 10): List<RunInfo> =
        source.recentRuns(repo, workflow, lookback).filter { tag == null || tagOf(it) == tag }.take(limit)

    /**
     * The image tag a run builds, from `tidepool.tag=<tag>` in its name. A branch push names the branch as is
     * (`feature/Cart_v2`), so it's slugged the way the workflow slugs it (`feature-cart-v2`).
     */
    fun tagOf(run: RunInfo): String? = marker.find(run.title)?.groupValues?.get(1)?.let(::tagSlug)

    private companion object {
        val marker = Regex("""(?:^|\s)tidepool\.tag=(\S+)""")
    }

    fun progress(repo: String, run: RunInfo, now: Instant = Instant.now()): BuildProgress {
        val base = BuildProgress(run.id, run.url, BuildProgress.State.QUEUED, run.headSha)
        return when {
            run.status == "completed" && run.conclusion == "success" -> base.copy(state = BuildProgress.State.SUCCEEDED)
            run.status == "completed" -> {
                val jobs = source.jobs(repo, run.id)
                val failed = jobs.firstOrNull { it.conclusion == "failure" } ?: jobs.firstOrNull { it.conclusion != "success" }
                val step = failed?.steps?.firstOrNull { it.conclusion == "failure" }
                base.copy(state = BuildProgress.State.FAILED, job = failed?.name, stepName = step?.name, stepNumber = step?.number)
            }
            run.status in setOf("queued", "waiting", "pending", "requested") -> base
            else -> {
                val job = source.jobs(repo, run.id).firstOrNull { it.status == "in_progress" }
                val step = job?.steps?.firstOrNull { it.status == "in_progress" }
                base.copy(
                    state = BuildProgress.State.IN_PROGRESS,
                    job = job?.name,
                    stepNumber = step?.number,
                    stepCount = job?.steps?.size,
                    stepName = step?.name,
                    elapsed = job?.startedAt?.let { Duration.between(it, now) },
                )
            }
        }
    }
}

/** A branch name as the build workflow turns it into a tag: lowercase, runs of other characters become `-`. */
fun tagSlug(name: String) = name.lowercase().replace(Regex("[^a-z0-9.]+"), "-").trim('-')
