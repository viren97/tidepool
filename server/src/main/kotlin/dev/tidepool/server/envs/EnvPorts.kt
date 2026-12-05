package dev.tidepool.server.envs

import dev.tidepool.core.resolve.RequestedService
import dev.tidepool.core.tide.DataMode
import dev.tidepool.server.deployer.DeployProgress
import dev.tidepool.server.deployer.DeployRequest
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvStatus
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue

/** What `POST /api/v1/envs` asked for, stored as the CREATE job's params (MVP.md §8). */
data class CreateEnvParams(
    val services: List<RequestedService>,
    val data: DataMode? = null,
    val build: Boolean = false,
    val wait: Boolean = false,
) {
    fun toJson(): String = json.writeValueAsString(this)

    companion object {
        fun fromJson(text: String): CreateEnvParams = json.readValue(text)
    }
}

/** What an env is rebuilt from (MVP.md §3.5): exact images and the data mode. */
data class Recipe(val services: List<ServiceImage>, val data: DataMode?) {
    fun digests() = services.associate { it.name to it.digest }
}

internal val json: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

/** Env rows, status and events, as the env jobs need them. JDBC in the server, in memory in tests. */
interface EnvState {
    fun env(namespace: String): EnvRecord
    fun setStatus(namespace: String, status: EnvStatus, detail: String? = null)
    /** Records a lifecycle event (MVP.md §7). */
    fun event(namespace: String, type: String, message: String)
    fun saveRecipe(namespace: String, recipe: Recipe)
    fun recipe(namespace: String): Recipe?
}

/** Applies an env to the cluster. The server uses the fabric8 `Deployer`. */
interface EnvDeployer {
    fun deploy(request: DeployRequest, progress: (DeployProgress) -> Unit)

    /** The env's Postgres password: the one already in the cluster, or a new one. Must not change once set. */
    fun postgresPassword(namespace: String): String
}

/** Starts a service's build workflow for a tag (`--build`). */
fun interface BuildDispatcher {
    fun dispatch(repo: String, workflow: String, tag: String)
}
