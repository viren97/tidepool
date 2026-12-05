package dev.tidepool.core.resolve

import dev.tidepool.core.tide.DataMode

/** One service's database inside the env's shared Postgres, with how to fill it. */
data class ServiceDatabase(
    val service: String,
    val database: String,
    val data: DataMode,
    /** Run in the service's image before it starts; empty when the service has no migrations. */
    val migrate: List<String>,
    /** SQL file inside the image, loaded after [migrate] when [data] is [DataMode.SEED]. */
    val seed: String?,
)

/** The env's single Postgres, with one database per service that asked for one. */
data class PostgresPlan(val databases: List<ServiceDatabase>)

/** The env's single Kafka, with the union of every service's topics. */
data class KafkaPlan(val topics: List<String>)

/** Dependencies an env runs (MVP.md §2): each is null/false when no service needs it. */
data class InfraPlan(
    val postgres: PostgresPlan?,
    val kafka: KafkaPlan?,
    val redis: Boolean,
)

/**
 * Resolver part 2 (MVP.md §2): merges the `requires` blocks of an env's services into one Postgres
 * (a database per service), one Kafka (union of topics, in first-seen order) and one Redis.
 */
object InfraMerger {

    /**
     * @param dataOverride the env's `--data` choice; when given it replaces each service's `data`.
     * @throws ResolveException when two services ask for the same database.
     */
    fun merge(services: List<ResolvedService>, dataOverride: DataMode? = null): InfraPlan {
        val databases = services.mapNotNull { svc ->
            svc.tide.requires.postgres?.let { pg ->
                ServiceDatabase(svc.name, pg.database, dataOverride ?: pg.data, pg.migrate, pg.seed)
            }
        }
        databases.groupBy { it.database }.forEach { (db, users) ->
            if (users.size > 1) throw ResolveException(ResolveProblem.SharedDatabase(db, users.map { it.service }))
        }
        val kafkaUsers = services.mapNotNull { it.tide.requires.kafka }
        return InfraPlan(
            postgres = databases.takeIf { it.isNotEmpty() }?.let(::PostgresPlan),
            kafka = if (kafkaUsers.isEmpty()) null else KafkaPlan(kafkaUsers.flatMap { it.topics }.distinct()),
            redis = services.any { it.tide.requires.redis != null },
        )
    }
}
