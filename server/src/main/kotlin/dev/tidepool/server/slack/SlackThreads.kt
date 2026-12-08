package dev.tidepool.server.slack

import dev.tidepool.server.envs.EnvEventPublished
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.schedule.OffHoursScheduler
import dev.tidepool.server.store.EnvRecord
import dev.tidepool.server.store.EnvRepository
import dev.tidepool.server.store.EnvStatus
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The requester's thread (MVP.md §7, backlog G3): the one message `/tide up` posted is edited with `chat.update`
 * on every event of its env, and every 30 s while a build runs (build steps change without events). The off-hours
 * warning is also posted as a reply that mentions the owner, so they see it in time.
 */
class SlackThreads(
    private val envs: EnvService,
    private val repo: EnvRepository,
    private val api: SlackApi,
    private val actions: TideActions,
    private val executor: Executor,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Last text sent per env, so unchanged messages aren't re-sent. */
    private val sent = ConcurrentHashMap<String, String>()

    @TransactionalEventListener(fallbackExecution = true)
    fun on(published: EnvEventPublished) {
        val event = published.event
        executor.execute {
            try {
                val env = repo.findById(event.namespace).orElse(null) ?: return@execute
                refresh(env)
                if (event.type == OffHoursScheduler.WARNING) reply(env, actions.warningMessage("${mention(env)} ${event.message}", env.namespace))
            } catch (e: Exception) {
                log.warn("Couldn't update the Slack thread of {}: {}", event.namespace, e.message)
            }
        }
    }

    @Scheduled(fixedDelayString = "\${tidepool.slack.build-refresh:30s}", initialDelayString = "\${tidepool.slack.build-refresh:30s}")
    fun refreshBuilding() {
        repo.findByStatusNotOrderByCreatedAt().filter { it.status == EnvStatus.WAITING_FOR_BUILD }.forEach {
            runCatching { refresh(it) }.onFailure { e -> log.warn("Couldn't update the Slack thread of {}: {}", it.namespace, e.message) }
        }
    }

    fun refresh(env: EnvRecord) {
        val channel = env.slackChannel ?: return
        val ts = env.slackThreadTs ?: return
        val message = if (env.status == EnvStatus.DELETED) SlackMessage("🗑 *${env.namespace}* deleted") else actions.threadMessage(envs.get(env.namespace))
        if (sent.put(env.namespace, message.text) == message.text) return
        api.update(channel, ts, message)
        if (env.status == EnvStatus.DELETED) sent.remove(env.namespace)
    }

    private fun reply(env: EnvRecord, message: SlackMessage) {
        val channel = env.slackChannel ?: return
        api.post(channel, message, threadTs = env.slackThreadTs)
    }

    private fun mention(env: EnvRecord) =
        env.ownerEmail?.let { runCatching { api.userIdByEmail(it) }.getOrNull() }?.let { "<@$it>" } ?: "@${env.owner}"
}
