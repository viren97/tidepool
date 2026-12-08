package dev.tidepool.server.slack

import com.slack.api.methods.MethodsClient
import com.slack.api.model.block.LayoutBlock
import java.time.ZoneId

/** A message for Slack: [text] (mrkdwn, also the notification fallback) and optional Block Kit [blocks]. */
data class SlackMessage(val text: String, val blocks: List<LayoutBlock> = emptyList(), val inChannel: Boolean = false)

data class SlackUser(val id: String, val email: String?, val zone: ZoneId?)

/** The few Web API calls Tidepool makes, so the bot logic can be tested without Slack. */
interface SlackApi {
    fun user(id: String): SlackUser

    /** For mentions; null when nobody in the workspace has that email. */
    fun userIdByEmail(email: String): String?

    /** Posts and returns the message's `ts`. */
    fun post(channel: String, message: SlackMessage, threadTs: String? = null): String

    fun update(channel: String, ts: String, message: SlackMessage)
}

class BoltSlackApi(private val client: MethodsClient) : SlackApi {
    override fun user(id: String): SlackUser {
        val res = client.usersInfo { it.user(id) }
        check(res.isOk) { "users.info failed: ${res.error}" }
        return SlackUser(id, res.user.profile?.email, res.user.tz?.let { runCatching { ZoneId.of(it) }.getOrNull() })
    }

    override fun userIdByEmail(email: String): String? {
        val res = client.usersLookupByEmail { it.email(email) }
        return if (res.isOk) res.user.id else null
    }

    override fun post(channel: String, message: SlackMessage, threadTs: String?): String {
        val res = client.chatPostMessage { r ->
            r.channel(channel).text(message.text).threadTs(threadTs).apply { if (message.blocks.isNotEmpty()) blocks(message.blocks) }
        }
        check(res.isOk) { "chat.postMessage to $channel failed: ${res.error}" }
        return res.ts
    }

    override fun update(channel: String, ts: String, message: SlackMessage) {
        val res = client.chatUpdate { r -> r.channel(channel).ts(ts).text(message.text).blocks(message.blocks) }
        check(res.isOk) { "chat.update in $channel failed: ${res.error}" }
    }
}
