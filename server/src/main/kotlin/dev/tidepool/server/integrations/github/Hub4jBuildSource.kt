package dev.tidepool.server.integrations.github

import org.kohsuke.github.GitHub

/** [BuildSource] over hub4j, with a client authenticated as the GitHub App installation. */
class Hub4jBuildSource(private val github: GitHub) : BuildSource {

    override fun recentRuns(repo: String, workflow: String, limit: Int): List<RunInfo> =
        github.getRepository(repo).getWorkflow(workflow).listRuns().withPageSize(minOf(limit, 100)).take(limit).map { r ->
            RunInfo(
                id = r.id,
                title = r.displayTitle ?: r.name,
                status = r.status.toString().lowercase(),
                conclusion = r.conclusion?.toString()?.lowercase(),
                url = r.htmlUrl.toString(),
                headSha = r.headSha,
                createdAt = r.createdAt.toInstant(),
            )
        }

    override fun jobs(repo: String, runId: Long): List<JobInfo> =
        github.getRepository(repo).getWorkflowRun(runId).listJobs().toList().map { j ->
            JobInfo(
                name = j.name,
                status = j.status.toString().lowercase(),
                conclusion = j.conclusion?.toString()?.lowercase(),
                startedAt = j.startedAt?.toInstant(),
                steps = j.steps.map { s -> StepInfo(s.number, s.name, s.status.toString().lowercase(), s.conclusion?.toString()?.lowercase()) },
            )
        }
}
