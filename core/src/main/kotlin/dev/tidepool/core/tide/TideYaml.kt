package dev.tidepool.core.tide

import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.module.kotlin.KotlinModule

/** Parses `tide.yaml` text into a [TideFile]. Thread-safe. */
object TideYaml {
    private val mapper: YAMLMapper = YAMLMapper.builder()
        .addModule(KotlinModule.Builder().build())
        // A typo like `requries:` must be an error, not a silently ignored key.
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .build()

    /**
     * Parses and validates: what callers outside tests should use.
     * @throws TideYamlException when the text can't be parsed.
     * @throws TideValidationException when it parses but breaks a rule.
     */
    fun load(text: String): TideFile = TideValidator.requireValid(parse(text))

    /** @throws TideYamlException when the YAML is malformed or doesn't match the `tide.yaml` shape. */
    fun parse(text: String): TideFile {
        if (text.isBlank()) throw TideYamlException("document is empty", path = "", line = null, column = null)
        return try {
            mapper.readValue(text, TideFile::class.java)
        } catch (e: JacksonException) {
            throw TideYamlException.from(e)
        }
    }
}

/**
 * A `tide.yaml` that can't be read. [path] is the field in dotted form (`requires.postgres.database`,
 * `requires.services[1]`), empty for the document root. [line] and [column] are 1-based when known.
 */
class TideYamlException(
    val reason: String,
    val path: String,
    val line: Int?,
    val column: Int?,
    cause: Throwable? = null,
) : RuntimeException(format(reason, path, line, column), cause) {
    companion object {
        internal fun from(e: JacksonException): TideYamlException {
            val path = e.path.joinToString("") { ref ->
                when {
                    ref.propertyName != null -> "." + ref.propertyName
                    ref.index >= 0 -> "[${ref.index}]"
                    else -> ""
                }
            }.removePrefix(".")
            val location = e.location
            val line = location?.lineNr?.takeIf { it > 0 }
            val column = location?.columnNr?.takeIf { it > 0 }
            val reason = e.originalMessage.lineSequence().first().substringBefore(" (for ")
            return TideYamlException(reason, path, line, column, e)
        }

        private fun format(reason: String, path: String, line: Int?, column: Int?): String = buildString {
            append("tide.yaml")
            if (line != null) append(":").append(line).also { if (column != null) append(":").append(column) }
            if (path.isNotEmpty()) append(" at '").append(path).append("'")
            append(": ").append(reason)
        }
    }
}
