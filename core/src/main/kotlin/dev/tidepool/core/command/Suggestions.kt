package dev.tidepool.core.command

/** "Did you mean …?" matching for commands, flags and env names (MVP.md §8 error table). */
object Suggestions {

    /** The candidate closest to [input], if it is close enough to be a likely typo. */
    fun closest(input: String, candidates: Collection<String>): String? {
        val maxDistance = when {
            input.length <= 2 -> 1
            input.length <= 5 -> 2
            else -> 3
        }
        return candidates
            .map { it to distance(input.lowercase(), it.lowercase()) }
            .filter { (_, d) -> d <= maxDistance }
            .minWithOrNull(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first })
            ?.first
    }

    /** Optimal string alignment distance: Levenshtein plus swapping two neighbours (`orders-pr-24` / `-42`). */
    fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }
}
