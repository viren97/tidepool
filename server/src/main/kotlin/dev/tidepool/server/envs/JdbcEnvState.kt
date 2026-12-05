package dev.tidepool.server.envs

import dev.tidepool.core.tide.DataMode
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.store.EnvRecipeRepository
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.EventRepository
import org.springframework.dao.OptimisticLockingFailureException
import tools.jackson.module.kotlin.readValue
import java.time.Instant

/** [EnvState] over the `envs`, `env_recipes` and `events` tables. */
open class JdbcEnvState(
    private val envs: EnvRepository,
    private val recipes: EnvRecipeRepository,
    private val events: EventRepository,
) : EnvState {

    override fun env(namespace: String): EnvRecord = envs.findById(namespace).orElseThrow { NoSuchElementException("No env $namespace") }

    /** Retries once on an optimistic-lock conflict (e.g. an `extend` saved at the same moment). */
    override fun setStatus(namespace: String, status: EnvStatus, detail: String?) {
        repeat(2) { attempt ->
            try {
                val env = env(namespace)
                envs.save(env.copy(status = status, statusDetail = detail, updatedAt = Instant.now()))
                return
            } catch (e: OptimisticLockingFailureException) {
                if (attempt == 1) throw e
            }
        }
    }

    override fun event(namespace: String, type: String, message: String) {
        events.save(EventRecord(namespace = namespace, type = type, message = message))
    }

    override fun saveRecipe(namespace: String, recipe: Recipe) {
        recipes.upsert(namespace, json.writeValueAsString(recipe.services), recipe.data?.name)
    }

    override fun recipe(namespace: String): Recipe? = recipes.findById(namespace).orElse(null)?.let { r ->
        Recipe(json.readValue<List<ServiceImage>>(r.services), r.dataMode?.let { DataMode.valueOf(it.name) })
    }
}
