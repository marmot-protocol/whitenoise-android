package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.modelChangesForPrompt
import dev.ipf.whitenoise.android.ui.conversation.ConversationComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.composerModelSendCheckFor

internal class ComposerAgentChrome(
    val status: @Composable () -> Unit,
    val stop: ComposerStopAction?,
    val modelGate: ComposerModelGate?,
    val recipientPreview: @Composable (String) -> ComposerAgentRecipientPreview?,
)

/** Supplies the agent status and send actions for one visible conversation composer. */
@Composable
internal fun rememberComposerAgentChrome(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    textState: ComposerTextState,
    attachments: ConversationComposerAttachments,
    onReviewAgentItem: (String) -> Unit,
): ComposerAgentChrome =
    rememberComposerAgentChrome(
        controller = controller,
        activity = activity,
        textState = textState,
        hasPendingAttachments = attachments.hasPending,
        captureAttachmentOwner = attachments::captureWaitingSendOwner,
        onReviewAgentItem = onReviewAgentItem,
    )

/**
 * Supplies the agent status and draft-isolated model gate for one visible conversation composer. A Send that waits for
 * its recipients ends once [captureAttachmentOwner]'s result turns false.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerAgentChrome(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    textState: ComposerTextState,
    hasPendingAttachments: Boolean,
    captureAttachmentOwner: () -> () -> Boolean,
    onReviewAgentItem: (String) -> Unit,
): ComposerAgentChrome {
    val working = rememberWorkingAgentTurns(controller, controller.appState)
    val sessions = rememberComposerModelSessions(controller)
    val progress = rememberAgentRequestProgress(controller)
    val target = activity?.messageTarget?.pubkeyHex
    // Once a choice was answered the gate stays, so a waiting Send sees the answer count after the last choice goes.
    val keepsModelGate = progress.trackedModelAgents.isNotEmpty() || progress.modelAnswers > 0L
    val canFollowUp = !hasPendingAttachments
    val latestCapture by rememberUpdatedState(captureAttachmentOwner)
    // A Send that waits only for the model check's read has no recipient preview, so the check pins it to its draft.
    val captureTap = remember(controller) { { controller.captureTap(latestCapture()) } }
    val status: @Composable () -> Unit =
        remember(controller, working, activity, onReviewAgentItem, target, textState, sessions, canFollowUp) {
            {
                val waiting = rememberAgentWaitingItems(controller, controller.appState)
                AgentRunningBar(waiting, working, controller, activity, onReviewAgentItem)
                ComposerAgentModelStatus(controller, target, textState, sessions, canFollowUp)
            }
        }
    val modelGate =
        remember(keepsModelGate, controller, target, progress, sessions, canFollowUp, captureTap) {
            if (keepsModelGate) {
                buildComposerModelGate(controller, target, progress, sessions, canFollowUp, captureTap)
            } else {
                null
            }
        }
    val stop =
        if (controller.isDirectConversation) {
            rememberComposerStopAction(working, controller, controller.appState)
        } else {
            null
        }
    val recipientPreview = rememberComposerAgentRecipientPreviewSlot(controller, target, captureAttachmentOwner)
    return remember(status, stop, modelGate, recipientPreview) {
        ComposerAgentChrome(status, stop, modelGate, recipientPreview)
    }
}

/**
 * Builds a draft-free model gate so keystrokes re-evaluate only inside [ComposerModelSendObserver]. With no choice
 * tracked it allows every draft without reading its recipients, and still reports the answer count. Each check
 * carries [captureTap], which pins a Send that waits for the check's read to the draft it was pressed on.
 */
@Suppress("LongParameterList") // The chrome owns every input and remembers the gate on all of them.
private fun buildComposerModelGate(
    controller: ConversationController,
    target: String?,
    progress: AgentRequestProgress,
    sessions: Map<String, AgentSelectorRead>,
    canFollowUp: Boolean,
    captureTap: () -> () -> Boolean,
): ComposerModelGate =
    { outgoing ->
        val tracked = progress.trackedModelAgents.isNotEmpty()
        val mentions =
            if (tracked) {
                rememberComposerModelMentions(controller, target, outgoing, allowBlank = !canFollowUp)
            } else {
                emptySet()
            }
        composerModelSendCheckFor(outgoing, mentions, progress.modelAnswers, captureTap) { addressed ->
            val changes = controller.modelChangesForPrompt(progress, addressed)
            changes.all {
                val current = sessions[it.target.agent.lowercase()]?.modelSession()
                it.allowsPrompt(current, allowFollowUp = canFollowUp && changes.size == 1)
            }
        }
    }
