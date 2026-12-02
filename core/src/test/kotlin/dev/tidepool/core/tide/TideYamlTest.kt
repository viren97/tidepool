package dev.tidepool.core.tide

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TideYamlTest {
    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")) { "missing fixture $name" }.readText()

    @Test
    fun `parses the full orders-api example from MVP section 5`() {
        val tide = TideYaml.parse(fixture("orders-api"))

        val expected = TideFile(
            service = "orders-api",
            image = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api",
            github = GitHubSource(repo = "acme/orders-api", workflow = "build.yml"),
            build = BuildSettings(timeout = "30m"),
            defaultTag = "main",
            port = 8080,
            health = "/healthz",
            expose = true,
            resources = Resources(cpu = "250m", memory = "512Mi"),
            requires = Requirements(
                services = listOf("payments-api"),
                postgres = PostgresRequirement(
                    database = "orders",
                    data = DataMode.SEED,
                    migrate = listOf("./bin/migrate", "up"),
                    seed = "seed/orders.sql",
                ),
                kafka = KafkaRequirement(topics = listOf("order-created", "order-paid")),
                redis = RedisRequirement(),
            ),
            env = mapOf(
                "DATABASE_URL" to "{{ postgres.url }}",
                "KAFKA_BROKERS" to "{{ kafka.brokers }}",
                "REDIS_URL" to "{{ redis.url }}",
                "PAYMENTS_URL" to "{{ services.payments-api.internalUrl }}",
            ),
            notify = Notify(channel = "#orders-team"),
        )
        assertEquals(expected, tide)
    }

    @Test
    fun `fills defaults for omitted fields`() {
        val tide = TideYaml.parse(fixture("payments-api"))

        assertEquals("main", tide.defaultTag)
        assertEquals("build.yml", tide.github.workflow)
        assertEquals("30m", tide.build.timeout)
        assertFalse(tide.expose)
        assertNull(tide.notify)
        assertNull(tide.requires.redis)
        assertEquals(emptyList<String>(), tide.requires.services)
        assertEquals(DataMode.EMPTY, tide.requires.postgres?.data)
        assertNull(tide.requires.postgres?.seed)
    }

    @Test
    fun `parses a frontend with no infra`() {
        val tide = TideYaml.parse(fixture("web"))

        assertEquals(listOf("orders-api"), tide.requires.services)
        assertNull(tide.requires.postgres)
        assertNull(tide.requires.kafka)
        assertEquals("{{ services.orders-api.url }}", tide.env["API_URL"])
    }

    @Test
    fun `minimal file needs only service, image and github repo`() {
        val tide = TideYaml.parse(
            """
            service: worker
            image: registry/worker
            github: { repo: acme/worker }
            """.trimIndent(),
        )

        assertEquals(Requirements(), tide.requires)
        assertEquals(emptyMap<String, String>(), tide.env)
        assertNull(tide.port)
    }

    @Test
    fun `missing required field names the field`() {
        val e = assertThrows<TideYamlException> {
            TideYaml.parse("service: worker\ngithub: { repo: acme/worker }\n")
        }
        assertEquals("image", e.path)
        assertTrue(e.message!!.contains("'image'"), e.message)
    }

    @Test
    fun `unknown key is rejected with its path and line`() {
        val e = assertThrows<TideYamlException> {
            TideYaml.parse(
                """
                service: worker
                image: registry/worker
                github: { repo: acme/worker }
                requires:
                  postgres:
                    database: w
                    datbase: typo
                """.trimIndent(),
            )
        }
        assertEquals("requires.postgres.datbase", e.path)
        assertEquals(7, e.line)
    }

    @Test
    fun `wrong type reports the list index`() {
        val e = assertThrows<TideYamlException> {
            TideYaml.parse(
                """
                service: worker
                image: registry/worker
                github: { repo: acme/worker }
                requires:
                  services: [a, { b: c }]
                """.trimIndent(),
            )
        }
        assertEquals("requires.services[1]", e.path)
    }

    @Test
    fun `unknown data mode is rejected`() {
        val e = assertThrows<TideYamlException> {
            TideYaml.parse(
                """
                service: worker
                image: registry/worker
                github: { repo: acme/worker }
                requires: { postgres: { database: w, data: snapshot } }
                """.trimIndent(),
            )
        }
        assertEquals("requires.postgres.data", e.path)
    }

    @Test
    fun `malformed yaml reports a line`() {
        val e = assertThrows<TideYamlException> { TideYaml.parse("service: [unclosed\nimage: x\n") }
        assertTrue(e.line != null, e.message)
    }

    @Test
    fun `empty document is rejected`() {
        val e = assertThrows<TideYamlException> { TideYaml.parse("  \n") }
        assertEquals("tide.yaml: document is empty", e.message)
    }
}
