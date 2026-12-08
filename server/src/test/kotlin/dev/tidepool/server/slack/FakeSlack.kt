package dev.tidepool.server.slack

/** Records what would be posted to Slack. */
class FakeSlack(private val failPostsTo: Set<String> = emptySet()) : SlackApi {
    data class Posted(val channel: String, val ts: String, val text: String, val threadTs: String?)

    val posts = mutableListOf<Posted>()
    val updates = mutableListOf<Posted>()

    override fun user(id: String) = SlackUser(id, "$id@acme.com", null)

    override fun userIdByEmail(email: String) = "U-" + email.substringBefore('@')

    override fun post(channel: String, message: SlackMessage, threadTs: String?): String {
        if (channel in failPostsTo) error("not_in_channel")
        val ts = "1700000000.%06d".format(posts.size + 1)
        posts += Posted(channel, ts, message.text, threadTs)
        return ts
    }

    override fun update(channel: String, ts: String, message: SlackMessage) {
        updates += Posted(channel, ts, message.text, null)
    }
}
