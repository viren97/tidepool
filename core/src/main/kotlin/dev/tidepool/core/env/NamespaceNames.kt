package dev.tidepool.core.env

/** Why a namespace name was refused. [message] is ready to show to the user (MVP.md §8 error table). */
sealed interface NameProblem {
    val message: String

    data class BadFormat(val name: String) : NameProblem {
        override val message =
            "\"$name\" isn't a valid namespace: use lowercase letters, digits and '-', " +
                "${NamespaceNames.MIN_LENGTH}–${NamespaceNames.MAX_LENGTH} chars, starting with a letter"
    }

    data class Reserved(val name: String) : NameProblem {
        override val message = "\"$name\" is reserved: pick another --name"
    }
}

/**
 * Env (= namespace) naming rules from MVP.md §3.1. Pure functions: whether a name is *taken* is
 * decided by the caller, which passes an `isTaken` check.
 */
object NamespaceNames {
    const val MIN_LENGTH = 3

    /** Keeps `<svc>-<namespace>` within the 63-char DNS label limit, with service names ≤ 30 chars. */
    const val MAX_LENGTH = 30

    /** Highest `-N` suffix tried before giving up. */
    const val MAX_SUFFIX = 99

    val RESERVED = setOf("default", "tidepool", "traefik")
    val RESERVED_PREFIXES = listOf("kube-", "aws-", "amazon-", "eks-")

    private val format = Regex("""[a-z]([a-z0-9-]*[a-z0-9])?""")
    private val serviceSuffix = Regex("""-(api|service|svc|server|app)$""")
    private val notAlnum = Regex("""[^a-z0-9]+""")
    private val notAlnumOrDash = Regex("""[^a-z0-9-]+""")
    private val dashes = Regex("""-{2,}""")

    // Auto-name part limits. 8 + 1 + 10 + 1 + 7 = 27 leaves room for a "-NN" suffix.
    private const val USER_MAX = 8
    private const val SERVICE_MAX = 10
    private const val AUTO_MAX = MAX_LENGTH - 3

    /** The problem with [name], or null when it's a usable namespace name. */
    fun check(name: String): NameProblem? = when {
        name.length !in MIN_LENGTH..MAX_LENGTH || !format.matches(name) -> NameProblem.BadFormat(name)
        isReserved(name) -> NameProblem.Reserved(name)
        else -> null
    }

    fun isValid(name: String) = check(name) == null

    fun isReserved(name: String) = name in RESERVED || RESERVED_PREFIXES.any { name.startsWith(it) }

    /**
     * The name used when `--name` isn't given: `<user>-<first-service>-<tag>`, shortened,
     * e.g. `asha`, `orders-api`, `pr-42` → `asha-orders-pr42`. Always passes [check] and leaves
     * room for a `-NN` suffix. Pass it through [firstFree] to avoid names already in use.
     */
    fun autoName(user: String, service: String, tag: String): String {
        val userPart = user.lowercase().replace(notAlnum, "").take(USER_MAX)
        val servicePart = slug(service.lowercase().replace(serviceSuffix, "")).take(SERVICE_MAX).trimEnd('-')
        val parts = listOf(userPart, servicePart).filter { it.isNotEmpty() }.toMutableList()
        val tagRoom = AUTO_MAX - parts.sumOf { it.length + 1 }
        val tagPart = tag.lowercase().replace(notAlnum, "").take(tagRoom.coerceAtLeast(0))
        if (tagPart.isNotEmpty()) parts += tagPart

        var name = parts.joinToString("-")
        if (name.firstOrNull()?.isLetter() != true || isReserved(name)) name = "env-$name"
        name = name.take(AUTO_MAX).trimEnd('-')
        while (name.length < MIN_LENGTH) name += "x"
        if (!isValid(name)) error("auto name '$name' broke the naming rules")
        return name
    }

    /**
     * [base] if it isn't taken, else the first free `base-2`, `base-3`, … up to `-$MAX_SUFFIX`,
     * shortening [base] when needed to stay within [MAX_LENGTH]. Null when all are taken.
     */
    fun firstFree(base: String, isTaken: (String) -> Boolean): String? {
        require(isValid(base)) { check(base)!!.message }
        if (!isTaken(base)) return base
        return suggestion(base, isTaken)
    }

    /** The first free `base-N` (N ≥ 2), for "already exists, try …" messages. Null when none is free. */
    fun suggestion(base: String, isTaken: (String) -> Boolean): String? =
        (2..MAX_SUFFIX).asSequence().map { withSuffix(base, it) }.firstOrNull { !isTaken(it) }

    private fun withSuffix(base: String, n: Int): String {
        val suffix = "-$n"
        return base.take(MAX_LENGTH - suffix.length).trimEnd('-') + suffix
    }

    private fun slug(s: String) = s.replace(notAlnumOrDash, "-").replace(dashes, "-").trim('-')
}
