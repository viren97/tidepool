package dev.tidepool.server.slack

import com.slack.api.model.block.Blocks.actions
import com.slack.api.model.block.Blocks.section
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.block.composition.BlockCompositions.markdownText
import com.slack.api.model.block.composition.BlockCompositions.plainText
import com.slack.api.model.block.composition.ConfirmationDialogObject
import com.slack.api.model.block.element.BlockElement
import com.slack.api.model.block.element.BlockElements.button
import dev.tidepool.server.envs.EnvRequestException
import dev.tidepool.server.envs.EnvService
import dev.tidepool.server.envs.EnvView
import dev.tidepool.server.envs.RefreshEnvRequest
import dev.tidepool.server.store.EnvStatus

/**
 * Buttons on Slack messages (MVP.md §7, backlog G4): Open, Extend 24h, Refresh, Keep tonight, Recreate and Delete
 * (with a confirm). Each button's value is the namespace; [handle] runs it for the person who clicked.
 */
class TideActions(private val envs: EnvService, private val format: SlackFormat) {

    fun handle(caller: SlackCaller, actionId: String, ns: String): String = try {
        when (actionId) {
            EXTEND -> { envs.extend(caller.handle, ns, "24h"); "Extending $ns by 24h" }
            REFRESH -> { envs.refresh(caller.handle, ns, RefreshEnvRequest()); "Refreshing $ns with the latest images" }
            KEEP -> envs.keepTonight(caller.handle, ns).message
            RECREATE -> { envs.recreate(caller.handle, ns, false); "Recreating $ns from its recipe" }
            DELETE -> { envs.delete(caller.handle, ns); "Deleting $ns" }
            RETRY -> { envs.retry(caller.handle, ns); "Retrying $ns from the failed step" }
            else -> "Unknown button $actionId"
        }
    } catch (e: EnvRequestException) {
        e.message ?: "Refused"
    }

    /** The tracking message with its buttons, as they fit the env's state. */
    fun threadMessage(env: EnvView): SlackMessage {
        val text = format.thread(env)
        if (env.status == EnvStatus.DELETED || env.status == EnvStatus.DELETING) return SlackMessage(text)
        val ns = env.namespace
        val buttons = buildList {
            add(button { it.actionId(OPEN).text(plainText("Open in UI")).url(format.envUrl(ns)) })
            if (env.status == EnvStatus.SLEEPING_DESTROYED) {
                add(button(RECREATE, "Recreate now", ns, primary = true))
            } else {
                if (env.lastJob?.status == "FAILED") add(button(RETRY, "Retry", ns, primary = true))
                add(button(EXTEND, "Extend 24h", ns))
                if (env.status == EnvStatus.READY || env.status == EnvStatus.FAILED) add(button(REFRESH, "Refresh", ns))
                add(button(KEEP, "Keep tonight", ns))
            }
            add(delete(ns, "Delete"))
        }
        return SlackMessage(text, blocks(text, buttons))
    }

    /** `/tide down`: nothing is deleted until the button (with its own confirm dialog) is clicked. */
    fun downConfirm(ns: String): SlackMessage {
        val text = "Delete *$ns*? Its namespace and data go away."
        return SlackMessage(text, blocks(text, listOf(delete(ns, "Delete $ns"))))
    }

    /** The off-hours warning reply: `[Keep tonight] [Destroy now]`. */
    fun warningMessage(text: String, ns: String) = SlackMessage(text, blocks(text, listOf(button(KEEP, "Keep tonight", ns, primary = true), delete(ns, "Destroy now"))))

    private fun blocks(text: String, buttons: List<BlockElement>): List<LayoutBlock> =
        listOf(section { it.text(markdownText(text.take(2900))) }, actions { it.blockId("tide").elements(buttons) })

    private fun button(id: String, label: String, ns: String, primary: Boolean = false): BlockElement =
        button { b -> b.actionId(id).text(plainText(label)).value(ns).apply { if (primary) style("primary") } }

    private fun delete(ns: String, label: String): BlockElement = button { b ->
        b.actionId(DELETE).text(plainText(label)).value(ns).style("danger").confirm(
            ConfirmationDialogObject.builder().title(plainText("Delete $ns?")).text(plainText("The namespace and its data are deleted. This can't be undone."))
                .confirm(plainText("Delete")).deny(plainText("Cancel")).style("danger").build(),
        )
    }

    companion object {
        const val OPEN = "tide_open"
        const val EXTEND = "tide_extend"
        const val REFRESH = "tide_refresh"
        const val KEEP = "tide_keep"
        const val RECREATE = "tide_recreate"
        const val DELETE = "tide_delete"
        const val RETRY = "tide_retry"
        val ALL = listOf(EXTEND, REFRESH, KEEP, RECREATE, DELETE, RETRY)
    }
}
