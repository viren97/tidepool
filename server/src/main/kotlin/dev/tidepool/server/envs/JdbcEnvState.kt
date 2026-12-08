package dev.tidepool.server.envs

import dev.tidepool.core.tide.DataMode
import dev.tidepool.server.deployer.ServiceImage
import dev.tidepool.server.store.EnvRecipeRepository
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.store.EventRecord
import dev.tidepool.server.store.EventRepository
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.OptimisticLockingFailureException
import tools.jackson.module.kotlin.readValue
import java.time.Instant

/** [EnvState] over the `envs`, `env_recipes` and `events` tables. */
open class JdbcEnvState(
    private val envs: EnvRepository,
    private val recipes: EnvRecipeRepository,
    private val events: EventRepository,
    private val publisher: ApplicationEventPublisher? = null,
) : EnvState {

    override fun env(namespace: String): EnvRecord = envs.findById(namespace).orElseThrow { NoSuchElementException("No env $namespace") }

    override fun setStatus(namespace: String, status: EnvStatus, detail: String?) =
        update(namespace) { it.copy(status = status, statusDetail = detail) }

    override fun setExpiry(namespace: String, expiresAt: Instant) = update(namespace) { it.copy(expiresAt = expiresAt) }

    override fun markDeleted(namespace: String) =
        update(namespace) { it.copy(status = EnvStatus.DELETED, statusDetail = null, deletedAt = Instant.now()) }

    override fun wokeUp(namespace: String, at: Instant) = update(namespace) { it.copy(awakeSince = at) }

    /** Read-modify-write, retried once on an optimistic-lock conflict (another job saved the row at the same moment). */
    private fun update(namespace: String, change: (EnvRecord) -> EnvRecord) {
        repeat(2) { attempt ->
            try {
                envs.save(change(env(namespace)).copy(updatedAt = Instant.now()))
                return
            } catch (e: OptimisticLockingFailureException) {
                if (attempt == 1) throw e
            }
        }
    }

    override fun event(namespace: String, type: String, message: String) = event(namespace, type, message, null)

    override fun event(namespace: String, type: String, message: String, actor: String?) {
        val saved = events.save(EventRecord(namespace = namespace, type = type, message = message, actor = actor))
        publisher?.publishEvent(EnvEventPublished(saved))
    }

    override fun saveRecipe(namespace: String, recipe: Recipe) {
        recipes.upsert(namespace, json.writeValueAsString(recipe.services), recipe.data?.name)
    }

    override fun recipe(namespace: String): Recipe? = recipes.findById(namespace).orElse(null)?.let { r ->
        Recipe(json.readValue<List<ServiceImage>>(r.services), r.dataMode?.let { DataMode.valueOf(it.name) })
    }
}
