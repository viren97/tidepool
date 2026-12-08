package dev.tidepool.server.local

import dev.tidepool.core.resolve.TideFileSource
import dev.tidepool.core.tide.TideFile
import dev.tidepool.core.tide.TideYaml
import dev.tidepool.server.api.ServiceCatalog
import dev.tidepool.server.envs.BuildDispatcher
import dev.tidepool.server.envs.EnvJobException
import dev.tidepool.server.integrations.aws.ImageRegistry
import dev.tidepool.server.integrations.github.BuildSource
import dev.tidepool.server.integrations.github.BuildTracker
import dev.tidepool.server.integrations.github.JobInfo
import dev.tidepool.server.integrations.github.RunInfo
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.io.File

/**
 * `tidepool.local` (docs/local-dev.md): run Tidepool on a laptop against k3d with no AWS or GitHub. tide.yaml comes from
 * folders (`examples/`), images from a local Docker registry, and builds are done by hand (`scripts/local/build.sh`).
 */
@ConfigurationProperties("tidepool.local")
data class LocalProperties(
    val enabled: Boolean = false,
    /** Folder with one sub-folder per service, each holding its `tide.yaml`. */
    val tideDir: String = "examples",
    /** The registry's HTTP API as the server reaches it. */
    val registryApi: String = "http://localhost:5001",
    /** The registry as the cluster pulls from it; replaces each tide.yaml's `image` host and path. */
    val imagePrefix: String = "k3d-tidepool-registry:5001",
)

/** `<dir>/<service>/tide.yaml`, with `image` pointed at the local registry. The tag is ignored: the folder is the code. */
class LocalTideFileSource(private val dir: File, private val imagePrefix: String) : TideFileSource {
    fun services(): List<String> = dir.listFiles { f -> File(f, "tide.yaml").isFile }.orEmpty().map { it.name }.sorted()

    override fun load(service: String, tag: String?): TideFile? {
        val file = File(File(dir, service), "tide.yaml").takeIf { it.isFile } ?: return null
        return TideYaml.load(file.readText()).let { it.copy(image = "$imagePrefix/${it.service}") }
    }
}

@Configuration
@ConditionalOnProperty(name = ["tidepool.local.enabled"], havingValue = "true")
class LocalConfig(private val props: LocalProperties) {
    init {
        LoggerFactory.getLogger(javaClass).warn(
            "Local mode: tide.yaml from {}, images from {} (pulled as {}), no GitHub builds", File(props.tideDir).absolutePath, props.registryApi, props.imagePrefix,
        )
    }

    @Bean
    fun localTideFiles() = LocalTideFileSource(File(props.tideDir), props.imagePrefix)

    @Bean
    fun localRegistry(): ImageRegistry = RegistryV2ImageRegistry(props.registryApi, props.imagePrefix)

    /** No GitHub: never a run to wait for, so a missing image fails at once with the hint below. */
    @Bean
    fun localBuilds() = BuildTracker(object : BuildSource {
        override fun recentRuns(repo: String, workflow: String, limit: Int) = emptyList<RunInfo>()
        override fun jobs(repo: String, runId: Long) = emptyList<JobInfo>()
    })

    @Bean
    fun localBuildDispatcher() = BuildDispatcher { repo, _, tag ->
        throw EnvJobException("Local mode can't start builds: run scripts/local/build.sh ${repo.substringAfter('/')} $tag")
    }

    @Bean
    fun localServiceCatalog(tideFiles: LocalTideFileSource, registry: ImageRegistry, builds: BuildTracker) =
        ServiceCatalog(tideFiles.services().associateWith { "local/$it" }, tideFiles, registry, builds)
}
