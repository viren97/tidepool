package dev.tidepool.core.tide

import jakarta.validation.Validation
import jakarta.validation.Validator
import org.hibernate.validator.HibernateValidator
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator

/** Formats shared by the annotations on [TideFile] and the checks in [TideValidator]. */
object TideRules {
    /** A Kubernetes DNS label: lowercase letters, digits and '-', starting with a letter, not ending in '-'. */
    const val DNS_LABEL = """[a-z]([a-z0-9-]*[a-z0-9])?"""
    const val DNS_LABEL_MESSAGE = "must be lowercase letters, digits and '-', starting with a letter and not ending in '-'"
    const val SERVICE_NAME_MAX = 30

    /** `registry[:port]/path/name`. The last segment can't hold ':' (a tag) and nothing can hold '@' (a digest). */
    const val IMAGE_REPO = """([^\s@/]+/)*[^\s@:/]+"""
    const val IMAGE_TAG = """[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}"""
    const val DURATION = """[1-9][0-9]*[smh]"""
    const val KAFKA_TOPIC = """[A-Za-z0-9._-]{1,249}"""
    const val ENV_NAME = """[A-Za-z_][A-Za-z0-9_]*"""
}

/** One problem in a `tide.yaml`. [path] uses the same dotted form as [TideYamlException.path]. */
data class TideViolation(val path: String, val message: String) {
    override fun toString() = "'$path' $message"
}

/** A `tide.yaml` that parsed but broke one or more rules. [violations] is sorted by path. */
class TideValidationException(val violations: List<TideViolation>) :
    RuntimeException(
        "tide.yaml is invalid:" + violations.joinToString("") { "\n  - $it" },
    )

/** Checks a parsed [TideFile]. Thread-safe. */
object TideValidator {
    private val validator: Validator by lazy {
        Validation.byProvider(HibernateValidator::class.java)
            .configure()
            // Messages here have no EL expressions, so no Jakarta EL implementation is needed.
            .messageInterpolator(ParameterMessageInterpolator())
            .buildValidatorFactory()
            .validator
    }

    private val dnsLabel = Regex(TideRules.DNS_LABEL)
    private val kafkaTopic = Regex(TideRules.KAFKA_TOPIC)
    private val envName = Regex(TideRules.ENV_NAME)

    /** Every rule broken by [tide], sorted by path then message. Empty when the file is valid. */
    fun validate(tide: TideFile): List<TideViolation> {
        val found = mutableListOf<TideViolation>()
        validator.validate(tide).mapTo(found) { TideViolation(it.propertyPath.toString(), it.message) }
        crossFieldChecks(tide, found)
        return found.distinct().sortedWith(compareBy({ it.path }, { it.message }))
    }

    /** @throws TideValidationException when [validate] finds anything. */
    fun requireValid(tide: TideFile): TideFile {
        val violations = validate(tide)
        if (violations.isNotEmpty()) throw TideValidationException(violations)
        return tide
    }

    private fun crossFieldChecks(tide: TideFile, out: MutableList<TideViolation>) {
        if (tide.expose && tide.port == null) out += TideViolation("expose", "needs 'port' to be set")
        if (tide.health != null && tide.port == null) out += TideViolation("health", "needs 'port' to be set")

        tide.requires.services.forEachIndexed { i, name ->
            val path = "requires.services[$i]"
            when {
                !dnsLabel.matches(name) -> out += TideViolation(path, TideRules.DNS_LABEL_MESSAGE)
                name.length > TideRules.SERVICE_NAME_MAX ->
                    out += TideViolation(path, "must be at most ${TideRules.SERVICE_NAME_MAX} chars")
                name == tide.service -> out += TideViolation(path, "a service can't require itself")
            }
        }
        duplicates(tide.requires.services, "requires.services", out)

        tide.requires.postgres?.let { pg ->
            if (pg.data == DataMode.SEED && pg.seed == null) {
                out += TideViolation("requires.postgres.seed", "is required when data is 'seed'")
            }
            if (pg.data == DataMode.EMPTY && pg.seed != null) {
                out += TideViolation("requires.postgres.seed", "is only used when data is 'seed'")
            }
            pg.migrate.forEachIndexed { i, arg ->
                if (arg.isBlank()) out += TideViolation("requires.postgres.migrate[$i]", "must not be blank")
            }
        }

        tide.requires.kafka?.let { kafka ->
            kafka.topics.forEachIndexed { i, topic ->
                if (!kafkaTopic.matches(topic)) {
                    out += TideViolation(
                        "requires.kafka.topics[$i]",
                        "must be 1–249 letters, digits, '.', '_' or '-'",
                    )
                }
            }
            duplicates(kafka.topics, "requires.kafka.topics", out)
        }

        tide.env.keys.forEach { key ->
            if (!envName.matches(key)) {
                out += TideViolation("env.$key", "isn't a valid env var name: use letters, digits and '_', not starting with a digit")
            }
        }
    }

    private fun duplicates(items: List<String>, path: String, out: MutableList<TideViolation>) {
        val firstIndex = mutableMapOf<String, Int>()
        items.forEachIndexed { i, item ->
            val first = firstIndex.putIfAbsent(item, i)
            if (first != null) out += TideViolation("$path[$i]", "duplicates $path[$first] ('$item')")
        }
    }
}
