package dev.tidepool.server.envs

/**
 * Env limits (MVP.md §6.5 `defaults.maxEnvsPerUser` / `maxEnvs`, §8 "Quota hit"; backlog E12). Envs asleep for
 * the night count: they keep their name and come back in the morning.
 */
object Quotas {
    /** Why a new env is refused, or null. [mine] are the user's envs that aren't deleted, oldest first. */
    fun refusal(mine: List<String>, total: Long, perUser: Int, overall: Int): String? = when {
        mine.size >= perUser -> "You have ${mine.size} envs (max $perUser): ${mine.joinToString(", ")}. Delete one with /tide down <ns>"
        total >= overall -> "Tidepool is at its limit of $overall envs. Try again when one is deleted, or ask an admin to raise maxEnvs"
        else -> null
    }
}
