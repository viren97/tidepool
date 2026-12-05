package dev.tidepool.server.integrations.github

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideFile
import dev.tidepool.core.tide.TideYaml
import org.kohsuke.github.GHFileNotFoundException
import org.kohsuke.github.GHRepository
import org.kohsuke.github.GitHub

/** What an image tag points at in Git (MVP.md §4.1 tag conventions). */
sealed interface TagRef {
    /** A ref the contents API accepts: a commit sha, branch or Git tag name. */
    val contentsRef: String

    /** `pr-<n>`: the PR's head branch and commit. */
    data class PullRequest(val number: Int, val branch: String, val sha: String) : TagRef {
        override val contentsRef get() = sha
    }

    /** A branch slug (`main`, `feature-cart`). */
    data class Branch(val name: String, val sha: String) : TagRef {
        override val contentsRef get() = sha
    }

    /** `sha-<7>`. There is no branch, so it can't be built with `--build`. */
    data class Commit(val shortSha: String) : TagRef {
        override val contentsRef get() = shortSha
    }

    /** A release tag (`1.4.0`, `v1.4.0`). */
    data class Release(val tag: String) : TagRef {
        override val contentsRef get() = tag
    }
}

class GitHubLookupException(message: String) : RuntimeException(message)

/** Repo lookups for builds (backlog D4): tag → Git ref, `workflow_dispatch`, `tide.yaml` at a commit. */
class GitHubRepos(private val github: GitHub) {

    private val pr = Regex("""pr-(\d+)""")
    private val sha = Regex("""sha-([0-9a-f]{7,40})""")
    private val semver = Regex("""v?\d+\.\d+\.\d+([-+][0-9A-Za-z.-]+)?""")

    fun resolveTag(repo: String, tag: String): TagRef {
        val r = repository(repo)
        pr.matchEntire(tag)?.let { m ->
            val pull = notFound("No pull request ${m.groupValues[1]} in $repo") { r.getPullRequest(m.groupValues[1].toInt()) }
            return TagRef.PullRequest(pull.number, pull.head.ref, pull.head.sha)
        }
        sha.matchEntire(tag)?.let { return TagRef.Commit(it.groupValues[1]) }
        if (semver.matches(tag)) return TagRef.Release(tag)
        val branch = r.branches.values.firstOrNull { slug(it.name) == tag }
            ?: throw GitHubLookupException("No branch in $repo matches tag $tag")
        return TagRef.Branch(branch.name, branch.shA1)
    }

    /**
     * Starts the build workflow on the tag's branch (`/tide up … --build`, MVP.md §4.2), passing the tag as the
     * `tag` input so a PR build is also pushed, and named, as `pr-<n>` (docs/build-workflow.md).
     */
    fun dispatchBuild(repo: String, workflow: String, tag: String): TagRef {
        val ref = resolveTag(repo, tag)
        val branch = when (ref) {
            is TagRef.PullRequest -> ref.branch
            is TagRef.Branch -> ref.name
            is TagRef.Release -> ref.tag
            is TagRef.Commit -> throw GitHubLookupException("$tag is a commit, not a branch: it can't be built with --build")
        }
        repository(repo).getWorkflow(workflow).dispatch(branch, mapOf<String, Any>("tag" to tag))
        return ref
    }

    /** `tide.yaml` at [ref], parsed and validated. Null when the file doesn't exist there. */
    fun tideYaml(repo: String, ref: String?): TideFile? {
        val r = repository(repo)
        val text = try {
            (if (ref == null) r.getFileContent(TIDE_YAML) else r.getFileContent(TIDE_YAML, ref)).read().readAllBytes().decodeToString()
        } catch (e: GHFileNotFoundException) {
            return null
        }
        return TideYaml.load(text)
    }

    /** Branch name as the reusable workflow turns it into a tag: lowercase, runs of other characters become `-`. */
    fun slug(branch: String) = tagSlug(branch)

    private fun repository(repo: String): GHRepository = notFound("Can't read GitHub repo $repo") { github.getRepository(repo) }

    private fun <T> notFound(message: String, block: () -> T): T = try {
        block()
    } catch (e: GHFileNotFoundException) {
        throw GitHubLookupException(message)
    }

    companion object {
        const val TIDE_YAML = "tide.yaml"
    }
}

/**
 * Reads each service's `tide.yaml` from GitHub at the commit of the requested tag, so manifest and
 * code match (MVP.md §5). [repos] maps service name → `owner/name`, from config `github.services`.
 */
class GitHubTideFileSource(private val repos: Map<String, String>, private val github: GitHubRepos) : TideFileSource {
    override fun load(service: String, tag: String?): TideFile? {
        val repo = repos[service] ?: return null
        return github.tideYaml(repo, tag?.let { github.resolveTag(repo, it).contentsRef })
    }
}
