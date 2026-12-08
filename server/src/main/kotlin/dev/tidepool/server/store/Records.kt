package dev.tidepool.server.store

import org.springframework.data.annotation.Id
import org.springframework.data.annotation.Version
import org.springframework.data.relational.core.mapping.Table
import java.time.Instant

/** Env lifecycle (MVP.md §2). */
enum class EnvStatus {
    PENDING, RESOLVING, WAITING_FOR_BUILD, PROVISIONING, DEPLOYING, READY, UPDATING, FAILED, DELETING, DELETED, SLEEPING_DESTROYED,
}

@Table("envs")
data class EnvRecord(
    @Id val namespace: String,
    val owner: String,
    val ownerEmail: String? = null,
    /** The requester's timezone (from Slack), for `requester` schedules. */
    val ownerTz: String? = null,
    val status: EnvStatus = EnvStatus.PENDING,
    val statusDetail: String? = null,
    val schedule: String,
    val recreateMorning: Boolean = false,
    val keepUntil: Instant? = null,
    val expiresAt: Instant,
    val slackChannel: String? = null,
    val slackThreadTs: String? = null,
    /** The env's thread in `#tidepool-status`. */
    val slackStatusTs: String? = null,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
    val deletedAt: Instant? = null,
    /** When it last came up (recreated after a night asleep); null means [createdAt]. */
    val awakeSince: Instant? = null,
    /** Null until first saved; Spring Data JDBC uses it to tell inserts from updates and for optimistic locking. */
    @Version val version: Int? = null,
)

enum class DataModeColumn { EMPTY, SEED }

@Table("env_recipes")
data class EnvRecipeRecord(
    @Id val namespace: String,
    /** JSON list of `{name, tag, digest}`. */
    val services: String,
    /** Null: each service keeps its own `data` from tide.yaml. */
    val dataMode: DataModeColumn?,
    val updatedAt: Instant = Instant.now(),
)

enum class JobKind { CREATE, REFRESH, EXTEND, DELETE, SLEEP, RECREATE }

enum class JobStatus { QUEUED, RUNNING, SUCCEEDED, FAILED }

@Table("jobs")
data class JobRecord(
    @Id val id: Long? = null,
    val namespace: String,
    val kind: JobKind,
    val status: JobStatus = JobStatus.QUEUED,
    /** JSON. */
    val params: String = "{}",
    val requestedBy: String? = null,
    val attempts: Int = 0,
    val maxAttempts: Int = 3,
    val runAfter: Instant = Instant.now(),
    val lockedBy: String? = null,
    val lockedAt: Instant? = null,
    val error: String? = null,
    val createdAt: Instant = Instant.now(),
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
)

enum class StepStatus { PENDING, RUNNING, DONE, FAILED, SKIPPED }

@Table("job_steps")
data class JobStepRecord(
    @Id val id: Long? = null,
    val jobId: Long,
    /** 1-based order within the job. */
    val position: Int,
    val name: String,
    val status: StepStatus = StepStatus.PENDING,
    val detail: String? = null,
    val error: String? = null,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
)

@Table("events")
data class EventRecord(
    @Id val id: Long? = null,
    val namespace: String,
    /** `created`, `waiting_for_build`, `ready`, `failed`, … (MVP.md §7). */
    val type: String,
    val message: String,
    /** JSON. */
    val data: String? = null,
    val actor: String? = null,
    val createdAt: Instant = Instant.now(),
)
