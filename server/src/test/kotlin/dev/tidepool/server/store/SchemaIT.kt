package dev.tidepool.server.store

import dev.tidepool.server.support.PostgresTestConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate

/** Flyway's V1 against a real Postgres (backlog E1). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig::class)
@Tag("integration")
class SchemaIT(@Autowired private val jdbc: JdbcTemplate) {

    private fun insertEnv(ns: String, status: String = "PENDING") = jdbc.update(
        "INSERT INTO envs (namespace, owner, status, schedule, expires_at) VALUES (?, 'asha', ?, 'office-ist', now() + interval '1 day')",
        ns, status,
    )

    @Test
    fun `all tables exist`() {
        val tables = jdbc.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history' ORDER BY 1",
            String::class.java,
        )
        assertEquals(listOf("env_recipes", "envs", "events", "job_steps", "jobs"), tables)
    }

    @Test
    fun `an env with a recipe, a job, its steps and events`() {
        insertEnv("orders-pr-42")
        jdbc.update("INSERT INTO env_recipes (namespace, services, data_mode) VALUES ('orders-pr-42', '[]', 'SEED')")
        val jobId = jdbc.queryForObject("INSERT INTO jobs (namespace, kind) VALUES ('orders-pr-42', 'CREATE') RETURNING id", Long::class.java)!!
        jdbc.update("INSERT INTO job_steps (job_id, position, name) VALUES (?, 1, 'resolve'), (?, 2, 'deploy')", jobId, jobId)
        jdbc.update("INSERT INTO events (namespace, type, message) VALUES ('orders-pr-42', 'created', 'created by asha')")

        assertEquals("QUEUED", jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String::class.java, jobId))
        assertEquals(listOf("PENDING", "PENDING"), jdbc.queryForList("SELECT status FROM job_steps WHERE job_id = ? ORDER BY position", String::class.java, jobId))
    }

    @Test
    fun `constraints reject bad data`() {
        assertThrows<DataIntegrityViolationException> { insertEnv("Bad_Name") }
        assertThrows<DataIntegrityViolationException> { insertEnv("orders-pr-43", status = "SLEEPING") }
    }

    @Test
    fun `step positions are unique per job`() {
        insertEnv("orders-pr-44")
        val jobId = jdbc.queryForObject("INSERT INTO jobs (namespace, kind) VALUES ('orders-pr-44', 'DELETE') RETURNING id", Long::class.java)!!
        jdbc.update("INSERT INTO job_steps (job_id, position, name) VALUES (?, 1, 'a')", jobId)
        assertThrows<DataIntegrityViolationException> { jdbc.update("INSERT INTO job_steps (job_id, position, name) VALUES (?, 1, 'b')", jobId) }
    }
}
