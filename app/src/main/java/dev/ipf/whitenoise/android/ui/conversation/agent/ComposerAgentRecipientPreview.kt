package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.state.hasVerifiedRoster

/** The agents the next message addresses. An absent override lets the toolbar show the saved default. */
internal data class ComposerAgentMention(
    val pubkeyHexes: List<String>,
)

internal val LocalComposerAgentMention = staticCompositionLocalOf<ComposerAgentMention?> { null }

/** [addressed] is null until the outgoing draft's recipients resolve. */
internal data class ComposerAgentRecipientPreview(
    val outgoing: String?,
    val addressed: List<String>?,
    val refresh: () -> Unit = {},
    /** Captured at Send. Its result turns false once the reply, edit, files or saved agent change. */
    val captureTap: () -> () -> Boolean = { { true } },
    /** Captured at Send. Its result turns true if only the saved agent's eligibility changed. */
    val captureTargetLost: () -> () -> Boolean = { { false } },
    /** Tells the person that the recipients of a tapped Send could not be read. */
    val onUnresolved: () -> Unit = {},
    val isCurrent: () -> Boolean,
) {
    /** Checks the submitted text and recipient eligibility against this preview. */
    fun canSend(text: String): Boolean = text == outgoing && addressed != null && isCurrent()
}

/** Reads the outgoing draft only in the composer slot. */
@Composable
internal fun rememberComposerAgentRecipientPreviewSlot(
    controller: ConversationController,
    target: String?,
    captureAttachmentOwner: () -> () -> Boolean,
): @Composable (String) -> ComposerAgentRecipientPreview? {
    val latestCapture by rememberUpdatedState(captureAttachmentOwner)
    return remember(controller, target) {
        { outgoing ->
            rememberComposerAgentRecipientPreview(controller, target, outgoing)
                ?.copy(
                    captureTap = { controller.captureTap(latestCapture()) },
                    captureTargetLost = { controller.captureTargetLost(latestCapture()) },
                )
        }
    }
}

/** The reply, edit and files at Send. The account and group cannot change: they belong to this controller. */
private fun ConversationController.captureDraft(sameAttachments: () -> Boolean): () -> Boolean {
    val reply = replySelectionVersion
    val editing = editingMessageId
    return { reply == replySelectionVersion && editing == editingMessageId && sameAttachments() }
}

/** The draft and the saved agent at Send. The roster may change while its recipients are read. */
internal fun ConversationController.captureTap(sameAttachments: () -> Boolean): () -> Boolean {
    val sameDraft = captureDraft(sameAttachments)
    val target = appState.currentControllerTargetHex(this)
    return { sameDraft() && target == appState.currentControllerTargetHex(this) }
}

/** True once the saved agent became or stopped being addressable, though nobody changed the draft or the choice. */
internal fun ConversationController.captureTargetLost(sameAttachments: () -> Boolean): () -> Boolean {
    val sameDraft = captureDraft(sameAttachments)
    val target = appState.currentControllerTargetHex(this)
    val savedTarget = {
        appState.agentMessageTargetPreferences.targetPubkeyHex(conversationAccountRef, group.groupIdHex)
    }
    val saved = savedTarget()
    return {
        val now = savedTarget()
        val sameChoice = now == saved || (now == null && hasLeftVerifiedRoster(saved))
        sameDraft() && sameChoice && target != appState.currentControllerTargetHex(this)
    }
}

/** The open chat clears a saved agent that left the group, so that is not the person's choice. */
private fun ConversationController.hasLeftVerifiedRoster(agent: String?): Boolean =
    shouldClearDepartedTarget(agent, hasVerifiedRoster(), members.map { it.memberIdHex })

/** Resolves the group agents the outbound draft addresses and pins that route through Send. */
@Composable
@Suppress("ReturnCount") // Direct chats, edits and groups with no eligible agent have no preview.
internal fun rememberComposerAgentRecipientPreview(
    controller: ConversationController,
    target: String?,
    outgoing: String,
): ComposerAgentRecipientPreview? {
    if (controller.isDirectConversation || controller.editingMessageId != null) return null
    val appState = controller.appState
    val savedTarget = appState.currentControllerTargetHex(controller)?.lowercase()
    val eligible = (rememberRosterAgents(controller).map(String::lowercase) + listOfNotNull(savedTarget)).distinct()
    if (eligible.isEmpty()) return null
    val attempt = remember(outgoing) { mutableIntStateOf(0) }
    val resolved = rememberComposerAgentMentions(controller, target, outgoing, attempt.intValue)
    val replyAuthor = controller.replyingTo?.sender?.lowercase()
    val addressed =
        resolved.mentions?.let { mentions ->
            // An empty draft is not parsed; the saved default gets the next message unless a reply names an agent.
            eligible
                .filter { it == replyAuthor || it in mentions }
                .ifEmpty { listOfNotNull(savedTarget.takeIf { outgoing.isBlank() }) }
        }
    return ComposerAgentRecipientPreview(
        outgoing,
        addressed,
        refresh = { attempt.intValue += 1 },
        onUnresolved = {
            val verified = controller.hasVerifiedRoster()
            appState.present(if (verified) R.string.toast_send_failed else R.string.toast_send_membership_verifying)
        },
        isCurrent = resolved.isCurrent,
    )
}
