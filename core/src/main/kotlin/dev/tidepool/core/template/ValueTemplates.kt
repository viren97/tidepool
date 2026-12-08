package dev.tidepool.core.template

import dev.tidepool.core.tide.TideViolation

/** How another service in the env can be reached. */
data class ServiceEndpoint(
    /** Container port, or null for a service with no port (consumers, workers). */
    val port: Int?,
    /** True when the service has a public route (`expose: true`). */
    val exposed: Boolean,
)

/**
 * What `{{ … }}` templates in one service's `env` can refer to. Built per service, because
 * `postgres.url` points at that service's own database.
 */
data class TemplateContext(
    val namespace: String,
    /** e.g. `tide.acme.dev`. */
    val baseDomain: String,
    /** This service's database in the env's Postgres, or null when it doesn't require Postgres. */
    val postgresDatabase: String? = null,
    /** True when the env runs Kafka. */
    val kafka: Boolean = false,
    /** True when the env runs Redis. */
    val redis: Boolean = false,
    /** Every service in the env, by name. */
    val services: Map<String, ServiceEndpoint> = emptyMap(),
    /** `https`, or `http` where nothing terminates TLS (the local k3d setup). */
    val urlScheme: String = "https",
)

/** Outcome of [ValueTemplates.renderEnv]: rendered values when [violations] is empty. */
data class RenderedEnv(val values: Map<String, String>, val violations: List<TideViolation>) {
    val ok get() = violations.isEmpty()
}

/**
 * Renders the `{{ … }}` templates in `tide.yaml` env values (MVP.md §5):
 *
 * | Template | Value |
 * |---|---|
 * | `{{ postgres.url }}` | `postgresql://postgres.<ns>.svc:5432/<database>` |
 * | `{{ kafka.brokers }}` | `kafka.<ns>.svc:9092` |
 * | `{{ redis.url }}` | `redis://redis.<ns>.svc:6379` |
 * | `{{ services.<svc>.internalUrl }}` | `http://<svc>.<ns>.svc:<port>` |
 * | `{{ services.<svc>.url }}` | `https://<svc>-<ns>.<baseDomain>` (needs `expose: true`) |
 *
 * Whitespace inside the braces is optional. Pure functions, no I/O.
 */
object ValueTemplates {
    const val POSTGRES_PORT = 5432
    const val KAFKA_PORT = 9092
    const val REDIS_PORT = 6379

    private val placeholder = Regex("""\{\{(.*?)}}""")

    /** Renders every value of [env]. Problems are reported with path `env.<KEY>`, sorted by path. */
    fun renderEnv(env: Map<String, String>, ctx: TemplateContext): RenderedEnv {
        val values = linkedMapOf<String, String>()
        val violations = mutableListOf<TideViolation>()
        for ((key, value) in env) {
            val problems = mutableListOf<String>()
            values[key] = render(value, ctx, problems)
            problems.mapTo(violations) { TideViolation("env.$key", it) }
        }
        return RenderedEnv(values, violations.sortedWith(compareBy({ it.path }, { it.message })))
    }

    /** Renders one value. Each problem found is added to [problems]; a bad template is left as written. */
    fun render(value: String, ctx: TemplateContext, problems: MutableList<String>): String {
        val rendered = placeholder.replace(value) { match ->
            val expr = match.groupValues[1].trim()
            resolve(expr, ctx).fold(
                onSuccess = { it },
                onFailure = { problems += it.message!!; match.value },
            )
        }
        // A "{{" left after replacing every closed placeholder has no "}}".
        if (placeholder.replace(value, "").contains("{{")) problems += "has '{{' without a closing '}}'"
        return rendered
    }

    private fun resolve(expr: String, ctx: TemplateContext): Result<String> {
        val ns = ctx.namespace
        val parts = expr.split('.')
        return when {
            expr.isEmpty() -> fail("has an empty template '{{ }}'")
            expr == "postgres.url" -> ctx.postgresDatabase
                ?.let { ok("postgresql://postgres.$ns.svc:$POSTGRES_PORT/$it") }
                ?: fail("uses {{ postgres.url }} but requires.postgres is not set")
            expr == "kafka.brokers" -> if (ctx.kafka) ok("kafka.$ns.svc:$KAFKA_PORT")
                else fail("uses {{ kafka.brokers }} but the env has no Kafka (add requires.kafka)")
            expr == "redis.url" -> if (ctx.redis) ok("redis://redis.$ns.svc:$REDIS_PORT")
                else fail("uses {{ redis.url }} but the env has no Redis (add requires.redis)")
            parts.size == 3 && parts[0] == "services" -> resolveService(parts[1], parts[2], expr, ctx)
            else -> fail("uses unknown template {{ $expr }}")
        }
    }

    private fun resolveService(name: String, field: String, expr: String, ctx: TemplateContext): Result<String> {
        if (field != "url" && field != "internalUrl") return fail("uses unknown template {{ $expr }}")
        val svc = ctx.services[name]
            ?: return fail("uses {{ $expr }} but service '$name' is not in the env (add it to requires.services)")
        return when (field) {
            "internalUrl" -> svc.port
                ?.let { ok("http://$name.${ctx.namespace}.svc:$it") }
                ?: fail("uses {{ $expr }} but service '$name' has no port")
            else -> if (svc.exposed) ok("${ctx.urlScheme}://$name-${ctx.namespace}.${ctx.baseDomain}")
                else fail("uses {{ $expr }} but service '$name' is not exposed (expose: true)")
        }
    }

    private fun ok(value: String) = Result.success(value)
    private fun fail(message: String) = Result.failure<String>(IllegalArgumentException(message))
}
