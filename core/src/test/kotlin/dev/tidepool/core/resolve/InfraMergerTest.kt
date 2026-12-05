package dev.tidepool.core.resolve

import dev.tidepool.core.tide.DataMode
import dev.tidepool.core.tide.GitHubSource
import dev.tidepool.core.tide.KafkaRequirement
import dev.tidepool.core.tide.PostgresRequirement
import dev.tidepool.core.tide.RedisRequirement
import dev.tidepool.core.tide.Requirements
import dev.tidepool.core.tide.TideFile
import dev.tidepool.core.tide.TideYaml
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class InfraMergerTest {

    private fun svc(name: String, requires: Requirements) = ResolvedService(
        name = name,
        tag = "main",
        tide = TideFile(service = name, image = "r/$name", github = GitHubSource("acme/$name"), requires = requires),
        requested = true,
    )

    private fun fixture(name: String) = ResolvedService(
        name, "main",
        TideYaml.load(requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")).readText()),
        requested = true,
    )

    @Test
    fun `merges the three example services`() {
        val plan = InfraMerger.merge(listOf(fixture("payments-api"), fixture("orders-api"), fixture("web")))

        assertEquals(
            PostgresPlan(
                listOf(
                    ServiceDatabase("payments-api", "payments", DataMode.EMPTY, listOf("java", "-jar", "app.jar", "--migrate-only"), null),
                    ServiceDatabase("orders-api", "orders", DataMode.SEED, listOf("./bin/migrate", "up"), "seed/orders.sql"),
                ),
            ),
            plan.postgres,
        )
        assertEquals(KafkaPlan(listOf("order-created", "order-paid")), plan.kafka)
        assertTrue(plan.redis)
    }

    @Test
    fun `no requirements means no infra`() {
        val plan = InfraMerger.merge(listOf(svc("web", Requirements())))
        assertEquals(InfraPlan(postgres = null, kafka = null, redis = false), plan)
    }

    @Test
    fun `kafka topics are a union in first-seen order, even when one service lists none`() {
        val plan = InfraMerger.merge(
            listOf(
                svc("a", Requirements(kafka = KafkaRequirement(listOf("x", "y")))),
                svc("b", Requirements(kafka = KafkaRequirement(listOf("y", "z")))),
                svc("c", Requirements(kafka = KafkaRequirement())),
            ),
        )
        assertEquals(KafkaPlan(listOf("x", "y", "z")), plan.kafka)
        assertNull(plan.postgres)
        assertFalse(plan.redis)
    }

    @Test
    fun `kafka with no topics still runs a broker`() {
        assertEquals(KafkaPlan(emptyList()), InfraMerger.merge(listOf(svc("a", Requirements(kafka = KafkaRequirement())))).kafka)
    }

    @Test
    fun `one redis however many services ask`() {
        val plan = InfraMerger.merge(
            listOf(svc("a", Requirements(redis = RedisRequirement())), svc("b", Requirements(redis = RedisRequirement()))),
        )
        assertTrue(plan.redis)
    }

    @Test
    fun `data override replaces each service's data mode`() {
        val plan = InfraMerger.merge(listOf(fixture("payments-api"), fixture("orders-api")), dataOverride = DataMode.EMPTY)
        assertEquals(listOf(DataMode.EMPTY, DataMode.EMPTY), plan.postgres!!.databases.map { it.data })

        val seeded = InfraMerger.merge(listOf(fixture("payments-api")), dataOverride = DataMode.SEED)
        assertEquals(DataMode.SEED, seeded.postgres!!.databases.single().data)
    }

    @Test
    fun `two services asking for the same database is an error`() {
        val e = assertThrows<ResolveException> {
            InfraMerger.merge(
                listOf(
                    svc("a", Requirements(postgres = PostgresRequirement("shared"))),
                    svc("b", Requirements(postgres = PostgresRequirement("shared"))),
                ),
            )
        }
        assertEquals(ResolveProblem.SharedDatabase("shared", listOf("a", "b")), e.problem)
        assertEquals("a and b all ask for Postgres database \"shared\": each service needs its own", e.message)
    }
}
