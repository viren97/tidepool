package dev.tidepool.server.store

import org.springframework.data.jdbc.repository.query.Modifying
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.ListCrudRepository

interface EnvRepository : ListCrudRepository<EnvRecord, String> {
    fun findByStatusNotOrderByCreatedAt(status: EnvStatus = EnvStatus.DELETED): List<EnvRecord>
    fun findByOwnerAndStatusNotOrderByCreatedAt(owner: String, status: EnvStatus = EnvStatus.DELETED): List<EnvRecord>
    fun countByStatusNot(status: EnvStatus = EnvStatus.DELETED): Long
    fun countByOwnerAndStatusNot(owner: String, status: EnvStatus = EnvStatus.DELETED): Long
}

interface EnvRecipeRepository : ListCrudRepository<EnvRecipeRecord, String> {
    /** The recipe's id is the env's namespace, so `save` can't tell insert from update: upsert instead. */
    @Modifying
    @Query(
        """INSERT INTO env_recipes (namespace, services, data_mode, updated_at) VALUES (:namespace, :services, :dataMode, now())
           ON CONFLICT (namespace) DO UPDATE SET services = EXCLUDED.services, data_mode = EXCLUDED.data_mode, updated_at = now()""",
    )
    fun upsert(namespace: String, services: String, dataMode: String?)
}

interface JobRepository : ListCrudRepository<JobRecord, Long> {
    fun findByNamespaceOrderByIdDesc(namespace: String): List<JobRecord>
    fun findByStatus(status: JobStatus): List<JobRecord>
    fun existsByNamespaceAndKindAndStatusIn(namespace: String, kind: JobKind, statuses: Collection<JobStatus>): Boolean
    fun existsByNamespaceAndKindAndCreatedAtGreaterThanEqual(namespace: String, kind: JobKind, since: java.time.Instant): Boolean
}

interface JobStepRepository : ListCrudRepository<JobStepRecord, Long> {
    fun findByJobIdOrderByPosition(jobId: Long): List<JobStepRecord>
}

interface EventRepository : ListCrudRepository<EventRecord, Long> {
    /** For SSE: events after the last one a client saw (`Last-Event-ID`). */
    fun findByNamespaceAndIdGreaterThanOrderById(namespace: String, afterId: Long): List<EventRecord>

    /** For SSE without `Last-Event-ID`: the most recent events, newest first. */
    fun findTop50ByNamespaceOrderByIdDesc(namespace: String): List<EventRecord>

    /** `keep --tonight` uses per user per week. */
    fun countByTypeAndActorAndCreatedAtGreaterThanEqual(type: String, actor: String, since: java.time.Instant): Int

    fun existsByNamespaceAndTypeAndCreatedAtGreaterThanEqual(namespace: String, type: String, since: java.time.Instant): Boolean
}
