package dev.tidepool.core.template

import dev.tidepool.core.tide.TideViolation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ValueTemplatesTest {

    private val ctx = TemplateContext(
        namespace = "orders-pr-42",
        baseDomain = "tide.acme.dev",
        postgresDatabase = "orders",
        kafka = true,
        redis = true,
        services = mapOf(
            "orders-api" to ServiceEndpoint(port = 8080, exposed = true),
            "payments-api" to ServiceEndpoint(port = 9000, exposed = false),
            "worker" to ServiceEndpoint(port = null, exposed = false),
        ),
    )

    private fun renderOne(value: String, context: TemplateContext = ctx): Pair<String, List<String>> {
        val problems = mutableListOf<String>()
        return ValueTemplates.render(value, context, problems) to problems
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "{{ postgres.url }}                       | postgresql://postgres.orders-pr-42.svc:5432/orders",
            "{{ kafka.brokers }}                      | kafka.orders-pr-42.svc:9092",
            "{{ redis.url }}                          | redis://redis.orders-pr-42.svc:6379",
            "{{ services.payments-api.internalUrl }}  | http://payments-api.orders-pr-42.svc:9000",
            "{{ services.orders-api.url }}            | https://orders-api-orders-pr-42.tide.acme.dev",
            "{{redis.url}}                            | redis://redis.orders-pr-42.svc:6379",
            "{{ services.orders-api.url }}/v1?x={{kafka.brokers}} | https://orders-api-orders-pr-42.tide.acme.dev/v1?x=kafka.orders-pr-42.svc:9092",
            "plain value                              | plain value",
            "single { brace }                         | single { brace }",
        ],
    )
    fun `renders supported templates`(input: String, expected: String) {
        val (out, problems) = renderOne(input)
        assertEquals(expected, out)
        assertEquals(emptyList<String>(), problems)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "{{ mysql.url }}                    | uses unknown template {{ mysql.url }}",
            "{{ services.orders-api.host }}     | uses unknown template {{ services.orders-api.host }}",
            "{{ }}                              | has an empty template '{{ }}'",
            "{{ services.billing.url }}         | uses {{ services.billing.url }} but service 'billing' is not in the env (add it to requires.services)",
            "{{ services.worker.internalUrl }}  | uses {{ services.worker.internalUrl }} but service 'worker' has no port",
            "{{ services.payments-api.url }}    | uses {{ services.payments-api.url }} but service 'payments-api' is not exposed (expose: true)",
            "{{ redis.url                       | has '{{' without a closing '}}'",
        ],
    )
    fun `reports bad templates and leaves them as written`(input: String, message: String) {
        val (out, problems) = renderOne(input)
        assertEquals(input, out)
        assertEquals(listOf(message), problems)
    }

    @Test
    fun `infra templates fail when the infra is missing`() {
        val bare = TemplateContext(namespace = "smoke-1", baseDomain = "tide.acme.dev")
        assertEquals(
            listOf("uses {{ postgres.url }} but requires.postgres is not set"),
            renderOne("{{ postgres.url }}", bare).second,
        )
        assertEquals(
            listOf("uses {{ kafka.brokers }} but the env has no Kafka (add requires.kafka)"),
            renderOne("{{ kafka.brokers }}", bare).second,
        )
        assertEquals(
            listOf("uses {{ redis.url }} but the env has no Redis (add requires.redis)"),
            renderOne("{{ redis.url }}", bare).second,
        )
    }

    @Test
    fun `renderEnv renders every value and keeps key order`() {
        val result = ValueTemplates.renderEnv(
            linkedMapOf(
                "DATABASE_URL" to "{{ postgres.url }}",
                "PAYMENTS_URL" to "{{ services.payments-api.internalUrl }}",
                "LOG_LEVEL" to "info",
            ),
            ctx,
        )
        assertTrue(result.ok)
        assertEquals(listOf("DATABASE_URL", "PAYMENTS_URL", "LOG_LEVEL"), result.values.keys.toList())
        assertEquals("http://payments-api.orders-pr-42.svc:9000", result.values["PAYMENTS_URL"])
        assertEquals("info", result.values["LOG_LEVEL"])
    }

    @Test
    fun `renderEnv reports every problem with the env key path, sorted`() {
        val result = ValueTemplates.renderEnv(
            linkedMapOf(
                "Z_URL" to "{{ services.nope.url }}",
                "A_URL" to "{{ nope }} and {{ redis.url",
            ),
            ctx,
        )
        assertFalse(result.ok)
        assertEquals(
            listOf(
                TideViolation("env.A_URL", "has '{{' without a closing '}}'"),
                TideViolation("env.A_URL", "uses unknown template {{ nope }}"),
                TideViolation("env.Z_URL", "uses {{ services.nope.url }} but service 'nope' is not in the env (add it to requires.services)"),
            ),
            result.violations,
        )
    }
}
