package dev.tidepool.server.store

import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.OptimisticLockingFailureException
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Spring Data JDBC repositories against Postgres (backlog E2). Each test uses its own namespaces. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig::class)
@Tag("integration")
class RepositoriesIT @Autowired constructor(
    private val envs: EnvRepository,
    private val recipes: EnvRecipeRepository,
    private val jobs: JobRepository,
    private val steps: JobStepRepository,
    private val events: EventRepository,
) {
    private val expires = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)

    private fun env(ns: String, owner: String = "asha") = envs.save(EnvRecord(namespace = ns, owner = owner, schedule = "office-ist", expiresAt = expires))

    @Test
    fun `envs round trip, update with optimistic locking, and filter by owner`() {
        val saved = env("repo-env-1")
        assertNotNull(saved.version)
        val loaded = envs.findById("repo-env-1").get()
        assertEquals(expires, loaded.expiresAt)
        assertEquals(EnvStatus.PENDING, loaded.status)

        val ready = envs.save(loaded.copy(status = EnvStatus.READY))
        assertEquals(saved.version!! + 1, ready.version)
        assertThrows<OptimisticLockingFailureException> { envs.save(loaded.copy(status = EnvStatus.FAILED)) }

        env("repo-env-2", owner = "ravi")
        envs.save(env("repo-env-3", owner = "ravi").copy(status = EnvStatus.DELETED))
        assertEquals(listOf("repo-env-2"), envs.findByOwnerAndStatusNotOrderByCreatedAt("ravi").map { it.namespace })
        assertEquals(1, envs.countByOwnerAndStatusNot("ravi"))
    }

    @Test
    fun `recipe upsert`() {
        env("repo-env-4")
        recipes.upsert("repo-env-4", """[{"name":"web","tag":"main","digest":"sha256:1"}]""", "SEED")
        recipes.upsert("repo-env-4", """[{"name":"web","tag":"main","digest":"sha256:2"}]""", "EMPTY")
        val r = recipes.findById("repo-env-4").get()
        assertEquals(DataModeColumn.EMPTY, r.dataMode)
        assertEquals("""[{"name":"web","tag":"main","digest":"sha256:2"}]""", r.services)
    }

    @Test
    fun `jobs with steps and events`() {
        env("repo-env-5")
        val job = jobs.save(JobRecord(namespace = "repo-env-5", kind = JobKind.CREATE, requestedBy = "asha"))
        assertNotNull(job.id)
        steps.saveAll(listOf("resolve", "deploy").mapIndexed { i, n -> JobStepRecord(jobId = job.id!!, position = i + 1, name = n) })
        assertEquals(listOf("resolve", "deploy"), steps.findByJobIdOrderByPosition(job.id!!).map { it.name })
        assertEquals(listOf(job.id), jobs.findByNamespaceOrderByIdDesc("repo-env-5").map { it.id })

        val first = events.save(EventRecord(namespace = "repo-env-5", type = "created", message = "created by asha"))
        events.save(EventRecord(namespace = "repo-env-5", type = "ready", message = "ready in 6m05s"))
        assertEquals(listOf("ready"), events.findByNamespaceAndIdGreaterThanOrderById("repo-env-5", first.id!!).map { it.type })
    }
}
