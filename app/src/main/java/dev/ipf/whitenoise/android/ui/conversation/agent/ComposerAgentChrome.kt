package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.modelChangesForPrompt
import dev.ipf.whitenoise.android.ui.conversation.ConversationComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState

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
    val tracksModelChange = progress.trackedModelAgents.isNotEmpty()
    val canFollowUp = !hasPendingAttachments
    val status: @Composable () -> Unit =
        remember(controller, working, activity, onReviewAgentItem, target, textState, sessions, canFollowUp) {
            {
                val waiting = rememberAgentWaitingItems(controller, controller.appState)
                AgentRunningBar(waiting, working, controller, activity, onReviewAgentItem)
                ComposerAgentModelStatus(controller, target, textState, sessions, canFollowUp)
            }
        }
    val modelGate =
        remember(tracksModelChange, controller, target, progress, sessions, canFollowUp) {
            if (tracksModelChange) buildComposerModelGate(controller, target, progress, sessions, canFollowUp) else null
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

/** Builds a draft-free model gate so keystrokes re-evaluate only inside [ComposerModelSendObserver]. */
private fun buildComposerModelGate(
    controller: ConversationController,
    target: String?,
    progress: AgentRequestProgress,
    sessions: Map<String, AgentSelectorRead>,
    canFollowUp: Boolean,
): ComposerModelGate =
    { outgoing ->
        val mentions = rememberComposerModelMentions(controller, target, outgoing)
        val changes = mentions?.let { controller.modelChangesForPrompt(progress, it) }
        ComposerModelSendCheck(
            outgoing = outgoing,
            allowed =
                changes?.all {
                    val current = sessions[it.target.agent.lowercase()]?.modelSession()
                    it.allowsPrompt(current, allowFollowUp = canFollowUp && changes.size == 1)
                } == true,
            modelAcceptances = progress.modelAcceptances,
        )
    }
