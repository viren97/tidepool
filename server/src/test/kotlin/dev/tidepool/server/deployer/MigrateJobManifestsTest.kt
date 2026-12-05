package dev.tidepool.server.deployer

import dev.tidepool.core.resolve.ResolvedService
import dev.tidepool.core.resolve.ServiceDatabase
import dev.tidepool.core.tide.DataMode
import dev.tidepool.core.tide.TideYaml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MigrateJobManifestsTest {

    private val orders = ResolvedService(
        "orders-api", "pr-42",
        TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/orders-api.yaml")).readText()),
        requested = true,
    )
    private val image = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api@sha256:abc"
    private val env = mapOf("DATABASE_URL" to "postgresql://postgres.ns.svc:5432/orders")

    private fun db(data: DataMode = DataMode.SEED, migrate: List<String> = listOf("./bin/migrate", "up"), seed: String? = "seed/orders.sql") =
        ServiceDatabase("orders-api", "orders", data, migrate, seed)

    @Test
    fun `migrate then copy seed then load it`() {
        val job = MigrateJobManifests.job("orders-pr-42", orders, db(), "sha256:abc", env)!!
        assertEquals("orders-api-migrate", job.metadata.name)
        val pod = job.spec.template.spec
        assertEquals("Never", pod.restartPolicy)

        val (migrate, copy) = pod.initContainers
        assertEquals(image, migrate.image)
        assertEquals(listOf("./bin/migrate", "up"), migrate.command)
        assertEquals(listOf("DATABASE_URL", "PGUSER", "PGPASSWORD"), migrate.env.map { it.name })

        assertEquals(image, copy.image)
        assertEquals(listOf("sh", "-ec", "cp 'seed/orders.sql' /tidepool-seed/seed.sql"), copy.command)

        val seed = pod.containers.single()
        assertEquals("postgres:17-alpine", seed.image)
        assertEquals(
            listOf("psql", "-v", "ON_ERROR_STOP=1", "-h", "postgres", "-p", "5432", "-d", "orders", "-f", "/tidepool-seed/seed.sql"),
            seed.command,
        )
        assertEquals(listOf("PGUSER", "PGPASSWORD"), seed.env.map { it.name })
        assertEquals("seed", pod.volumes.single().name)
    }

    @Test
    fun `empty data mode only migrates`() {
        val pod = MigrateJobManifests.job("ns", orders, db(data = DataMode.EMPTY), "sha256:abc", env)!!.spec.template.spec
        assertTrue(pod.initContainers.isNullOrEmpty())
        assertEquals("migrate", pod.containers.single().name)
        assertTrue(pod.volumes.isNullOrEmpty())
    }

    @Test
    fun `seed without migrations`() {
        val pod = MigrateJobManifests.job("ns", orders, db(migrate = emptyList()), "sha256:abc", env)!!.spec.template.spec
        assertEquals(listOf("copy-seed"), pod.initContainers.map { it.name })
        assertEquals("seed", pod.containers.single().name)
    }

    @Test
    fun `nothing to do means no job`() {
        assertNull(MigrateJobManifests.job("ns", orders, db(migrate = emptyList(), data = DataMode.EMPTY), "sha256:abc", env))
        assertNull(MigrateJobManifests.job("ns", orders, db(migrate = emptyList(), seed = null), "sha256:abc", env))
    }
}
