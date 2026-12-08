package dev.tidepool.server.slack

import dev.tidepool.server.web.AllowedDomainsUserService
import dev.tidepool.server.web.TidepoolUser
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** Who sent a command: Slack id, Tidepool handle (from the email, as the UI's sign-in does) and timezone. */
data class SlackCaller(val slackId: String, val handle: String, val email: String, val zone: ZoneId?)

class SlackUserException(message: String) : RuntimeException(message)

/** Maps Slack users to Tidepool users by email (backlog G6), cached for the process's life. */
class SlackUsers(private val api: SlackApi, private val allowedDomains: List<String>) {
    private val cache = ConcurrentHashMap<String, SlackCaller>()

    fun caller(slackId: String): SlackCaller = cache[slackId] ?: lookup(slackId).also { cache[slackId] = it }

    private fun lookup(slackId: String): SlackCaller {
        val user = api.user(slackId)
        val email = user.email ?: throw SlackUserException("Tidepool can't see your email: the Slack app needs the users:read.email scope")
        if (!AllowedDomainsUserService.allowed(email, allowedDomains)) {
            throw SlackUserException("$email isn't allowed to use Tidepool (allowed: ${allowedDomains.joinToString(", ")})")
        }
        return SlackCaller(slackId, TidepoolUser.handleFromEmail(email), email, user.zone)
    }
}
