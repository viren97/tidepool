package dev.tidepool.server.slack

import dev.tidepool.server.envs.EnvView
import dev.tidepool.server.store.EnvStatus
import dev.tidepool.server.web.Formats

/** Slack text for envs (MVP.md §7): the requester's thread message, `ls` lines, URLs. mrkdwn. */
class SlackFormat(private val fmt: Formats, val uiUrl: String) {

    fun emoji(status: EnvStatus) = when (status) {
        EnvStatus.READY -> "🟢"
        EnvStatus.FAILED -> "🔴"
        EnvStatus.WAITING_FOR_BUILD -> "🔨"
        EnvStatus.SLEEPING_DESTROYED -> "😴"
        EnvStatus.DELETING, EnvStatus.DELETED -> "🗑"
        else -> "⏳"
    }

    fun envUrl(ns: String) = "$uiUrl/envs/$ns"

    /** `<url|text>` link, or `text · url` style links already in a status detail turned into Slack links. */
    fun links(text: String) = text.replace(Regex("https?://\\S+")) { "<${it.value}|View run>" }

    /** The one message in the requester's thread, edited as the env progresses. */
    fun thread(env: EnvView): String = buildString {
        append("${emoji(env.status)} *${env.namespace}* · @${env.owner} · ${env.status}")
        if (env.status != EnvStatus.DELETED) append(" · TTL ${fmt.left(env.expiresAt)} left")
        env.statusDetail?.let { append("\n      ${links(it)}") }
        for (s in env.services) append("\n      `${s.name}:${s.tag}` ✅ ${s.digest.removePrefix("sha256:").take(12)}")
        env.lastJob?.takeIf { it.status == "FAILED" }?.error?.let { append("\n      ❗ ${links(it)}") }
        if (env.urls.isNotEmpty()) append("\n" + urls(env))
        if (env.status == EnvStatus.READY) append("\n      `kubectl -n ${env.namespace} get pods`")
        append("\n      <${envUrl(env.namespace)}|Open in Tidepool>")
    }

    fun urls(env: EnvView): String =
        if (env.urls.isEmpty()) "${env.namespace} has no public URLs yet" else env.urls.joinToString("\n") { "      $it" }

    fun ago(at: java.time.Instant) = fmt.ago(at)

    fun line(env: EnvView) =
        "${emoji(env.status)} <${envUrl(env.namespace)}|${env.namespace}> · @${env.owner} · ${env.status} · ${fmt.ago(env.createdAt)} · ${fmt.left(env.expiresAt)} left"
}
