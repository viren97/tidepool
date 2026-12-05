package dev.tidepool.core.resolve

import dev.tidepool.core.tide.TideFile

/** A service named in a command or API call. [tag] is null when none was given (`/tide up web`). */
data class RequestedService(val name: String, val tag: String? = null)

/** One service of an env, at the tag it will run, with its `tide.yaml` read at that tag. */
data class ResolvedService(
    val name: String,
    val tag: String,
    val tide: TideFile,
    /** True when the user named this service; false when it was pulled in by `requires.services`. */
    val requested: Boolean,
)

/**
 * Where `tide.yaml` files come from (GitHub in the server, maps in tests).
 * [load] with a null tag reads the file from the service's default branch; it is used only to learn
 * the service's `defaultTag`. Returns null when Tidepool doesn't know the service.
 */
fun interface TideFileSource {
    fun load(service: String, tag: String?): TideFile?
}

/** Why a set of services couldn't be resolved. [message] is ready to show to the user. */
sealed interface ResolveProblem {
    val message: String

    data class UnknownService(val name: String, val requiredBy: String?) : ResolveProblem {
        override val message =
            "Unknown service \"$name\"" + (requiredBy?.let { " (required by $it)" } ?: "") +
                ". See /tide services"
    }

    data class ConflictingTags(val name: String, val tags: List<String>) : ResolveProblem {
        override val message = "$name is requested more than once with different tags: ${tags.joinToString(", ")}"
    }

    data class Cycle(val path: List<String>) : ResolveProblem {
        override val message = "Services require each other in a loop: ${path.joinToString(" -> ")}"
    }

    data class SharedDatabase(val database: String, val services: List<String>) : ResolveProblem {
        override val message =
            "${services.joinToString(" and ")} all ask for Postgres database \"$database\": each service needs its own"
    }

    data class NameMismatch(val name: String, val tag: String, val declared: String) : ResolveProblem {
        override val message = "tide.yaml of $name at $tag declares service \"$declared\""
    }
}

class ResolveException(val problem: ResolveProblem) : RuntimeException(problem.message)

/**
 * Resolver part 1 (MVP.md §2, §5): expands `requires.services` recursively. A service the user named
 * runs at the tag given, or its `defaultTag`; a service pulled in by another runs at its `defaultTag`
 * unless the user named it with a tag. Each service appears once. The result lists dependencies before
 * the services that need them, so it is also a valid deploy order.
 */
class ServiceResolver(private val source: TideFileSource) {

    fun resolve(requested: List<RequestedService>): List<ResolvedService> {
        val explicitTags = explicitTags(requested)
        val requestedNames = requested.map { it.name }.toSet()
        val done = LinkedHashMap<String, ResolvedService>()
        val path = ArrayList<String>()

        fun visit(name: String, requiredBy: String?) {
            if (name in done) return
            if (name in path) throw ResolveException(ResolveProblem.Cycle(path.subList(path.indexOf(name), path.size) + name))
            path += name
            val tag = explicitTags[name] ?: defaultTag(name, requiredBy)
            val tide = source.load(name, tag) ?: throw ResolveException(ResolveProblem.UnknownService(name, requiredBy))
            if (tide.service != name) throw ResolveException(ResolveProblem.NameMismatch(name, tag, tide.service))
            tide.requires.services.forEach { visit(it, name) }
            path.removeAt(path.lastIndex)
            done[name] = ResolvedService(name, tag, tide, requested = name in requestedNames)
        }

        requested.forEach { visit(it.name, null) }
        return done.values.toList()
    }

    private fun explicitTags(requested: List<RequestedService>): Map<String, String> =
        requested.filter { it.tag != null }
            .groupBy({ it.name }, { it.tag!! })
            .mapValues { (name, tags) ->
                val distinct = tags.distinct()
                if (distinct.size > 1) throw ResolveException(ResolveProblem.ConflictingTags(name, distinct))
                distinct.single()
            }

    /** MVP.md §12: `defaultTag` from `tide.yaml`, else `main`. */
    private fun defaultTag(name: String, requiredBy: String?): String {
        val head = source.load(name, null) ?: throw ResolveException(ResolveProblem.UnknownService(name, requiredBy))
        return head.defaultTag.ifBlank { TideFile.DEFAULT_TAG }
    }
}
