package dev.tidepool.core.tide

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class TideValidatorTest {
    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResource("/fixtures/tide/$name.yaml")) { "missing fixture $name" }.readText()

    private val minimal = TideFile(
        service = "orders-api",
        image = "<acct>.dkr.ecr.ap-south-1.amazonaws.com/orders-api",
        github = GitHubSource(repo = "acme/orders-api"),
    )

    private fun paths(tide: TideFile) = TideValidator.validate(tide).map { it.path }

    @ParameterizedTest
    @ValueSource(strings = ["orders-api", "payments-api", "web"])
    fun `example fixtures are valid`(name: String) {
        assertEquals(emptyList<TideViolation>(), TideValidator.validate(TideYaml.parse(fixture(name))))
    }

    @Test
    fun `minimal file is valid`() {
        assertEquals(emptyList<TideViolation>(), TideValidator.validate(minimal))
    }

    @ParameterizedTest
    @ValueSource(strings = ["Orders", "orders_api", "-orders", "orders-", "1orders", "a-very-long-service-name-over-30"])
    fun `bad service names are rejected`(name: String) {
        assertEquals(listOf("service"), paths(minimal.copy(service = name)).distinct())
    }

    @ParameterizedTest
    @ValueSource(strings = ["acme/orders-api:main", "acme/orders-api@sha256:abc", "orders api", ""])
    fun `image with a tag or digest is rejected`(image: String) {
        assertEquals(listOf("image"), paths(minimal.copy(image = image)).distinct())
    }

    @Test
    fun `image registry may have a port`() {
        assertEquals(emptyList<String>(), paths(minimal.copy(image = "registry.local:5000/acme/orders-api")))
    }

    @Test
    fun `nested fields report a dotted path`() {
        val tide = minimal.copy(
            github = GitHubSource(repo = "orders-api", workflow = "build"),
            build = BuildSettings(timeout = "30 minutes"),
            resources = Resources(cpu = "a lot", memory = "512MB"),
            requires = Requirements(postgres = PostgresRequirement(database = "Orders-DB")),
            notify = Notify(channel = "orders-team"),
        )
        assertEquals(
            listOf(
                "build.timeout", "github.repo", "github.workflow", "notify.channel",
                "requires.postgres.database", "resources.cpu", "resources.memory",
            ),
            paths(tide),
        )
    }

    @Test
    fun `port must be in range`() {
        assertEquals(listOf("port"), paths(minimal.copy(port = 0)))
        assertEquals(listOf("port"), paths(minimal.copy(port = 70000)))
    }

    @Test
    fun `expose and health need a port`() {
        val violations = TideValidator.validate(minimal.copy(expose = true, health = "/healthz"))
        assertEquals(
            listOf(TideViolation("expose", "needs 'port' to be set"), TideViolation("health", "needs 'port' to be set")),
            violations,
        )
    }

    @Test
    fun `health must be a path`() {
        assertEquals(listOf("health"), paths(minimal.copy(port = 8080, health = "healthz")))
    }

    @Test
    fun `required services are checked per index`() {
        val tide = minimal.copy(requires = Requirements(services = listOf("payments-api", "Web", "orders-api", "payments-api")))
        val violations = TideValidator.validate(tide)
        assertEquals(listOf("requires.services[1]", "requires.services[2]", "requires.services[3]"), violations.map { it.path })
        assertEquals("a service can't require itself", violations[1].message)
        assertEquals("duplicates requires.services[0] ('payments-api')", violations[2].message)
    }

    @Test
    fun `seed file and data mode must agree`() {
        val seedWithoutFile = Requirements(postgres = PostgresRequirement(database = "orders", data = DataMode.SEED))
        assertEquals(
            listOf(TideViolation("requires.postgres.seed", "is required when data is 'seed'")),
            TideValidator.validate(minimal.copy(requires = seedWithoutFile)),
        )
        val fileWithoutSeed = Requirements(postgres = PostgresRequirement(database = "orders", seed = "seed/orders.sql"))
        assertEquals(listOf("requires.postgres.seed"), paths(minimal.copy(requires = fileWithoutSeed)))
    }

    @Test
    fun `blank migrate args are rejected`() {
        val req = Requirements(postgres = PostgresRequirement(database = "orders", migrate = listOf("./migrate", " ")))
        assertEquals(listOf("requires.postgres.migrate[1]"), paths(minimal.copy(requires = req)))
    }

    @Test
    fun `kafka topics are checked and deduplicated`() {
        val req = Requirements(kafka = KafkaRequirement(topics = listOf("order-created", "order created", "order-created")))
        assertEquals(
            listOf("requires.kafka.topics[1]", "requires.kafka.topics[2]"),
            paths(minimal.copy(requires = req)),
        )
    }

    @Test
    fun `env var names must be valid`() {
        val tide = minimal.copy(env = mapOf("DATABASE_URL" to "x", "1BAD" to "y", "has-dash" to "z"))
        assertEquals(listOf("env.1BAD", "env.has-dash"), paths(tide))
    }

    @Test
    fun `load parses and validates`() {
        val yaml = """
            service: orders-api
            image: acme/orders-api:latest
            github: { repo: acme/orders-api }
            expose: true
        """.trimIndent()
        val e = assertThrows<TideValidationException> { TideYaml.load(yaml) }
        assertEquals(listOf("expose", "image"), e.violations.map { it.path })
        assertTrue(e.message!!.contains("'image' must be an image repository without a tag or digest"), e.message)
    }

    @Test
    fun `load returns a valid file`() {
        assertEquals("web", TideYaml.load(fixture("web")).service)
    }
}
