package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.state.modelChangesForPrompt
import dev.ipf.whitenoise.android.ui.conversation.ConversationComposerAttachments
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive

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
        captureAttachmentOwner = attachments::captureHeldSendOwner,
        hasAttachmentCollection = attachments.mediaSlots.size + attachments.documentUris.size > 1,
        onReviewAgentItem = onReviewAgentItem,
    )

/** Supplies the agent status and draft-isolated model gate for one visible conversation composer. */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerAgentChrome(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    textState: ComposerTextState,
    hasPendingAttachments: Boolean,
    captureAttachmentOwner: () -> () -> Boolean,
    hasAttachmentCollection: Boolean = false,
    onReviewAgentItem: (String) -> Unit,
): ComposerAgentChrome {
    val working = rememberWorkingAgentTurns(controller, controller.appState)
    val sessions = rememberComposerModelSessions(controller)
    val progress = rememberAgentRequestProgress(controller)
    val composerScope = rememberCoroutineScope()
    val latestCaptureAttachmentOwner by rememberUpdatedState(captureAttachmentOwner)
    DisposableEffect(progress, textState) {
        onDispose { progress.heldSend.clearComposer(textState) }
    }
    val target = activity?.messageTarget?.agent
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
        remember(
            tracksModelChange,
            controller,
            target,
            progress,
            sessions,
            canFollowUp,
            textState,
            composerScope,
        ) {
            if (tracksModelChange) {
                buildComposerModelGate(
                    controller = controller,
                    target = target,
                    progress = progress,
                    sessions = sessions,
                    canFollowUp = canFollowUp,
                    textState = textState,
                    captureAttachmentOwner = { latestCaptureAttachmentOwner() },
                    composerScope = composerScope,
                )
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
    val recipientPreview: @Composable (String) -> ComposerAgentRecipientPreview? =
        remember(controller, target, hasAttachmentCollection) {
            { outgoing ->
                rememberComposerAgentRecipientPreview(
                    controller,
                    target,
                    outgoing,
                    hasCaptionedCollection = outgoing.isNotBlank() && controller.replyingTo == null && hasAttachmentCollection,
                )
            }
        }
    return remember(status, stop, modelGate, recipientPreview) { ComposerAgentChrome(status, stop, modelGate, recipientPreview) }
}

/** Builds a draft-free model gate so keystrokes re-evaluate only inside [ComposerModelSendObserver]. */
@Suppress("LongParameterList")
private fun buildComposerModelGate(
    controller: ConversationController,
    target: TargetAgent?,
    progress: AgentRequestProgress,
    sessions: Map<String, AgentSelectorRead>,
    canFollowUp: Boolean,
    textState: ComposerTextState,
    captureAttachmentOwner: () -> () -> Boolean,
    composerScope: CoroutineScope,
): ComposerModelGate =
    { outgoing ->
        val mentions = rememberComposerModelMentions(controller, target, outgoing)
        val changes = mentions?.let { controller.modelChangesForPrompt(progress, it) }
        val owner = controller.modelSendOwner(textState)
        val sameAttachments = captureAttachmentOwner()
        ComposerModelSendCheck(
            outgoing = outgoing,
            allowed =
                changes?.all {
                    val current = sessions[it.target.agent.lowercase()]?.modelSession()
                    it.allowsPrompt(current, allowFollowUp = canFollowUp && changes.size == 1)
                } == true,
            held = progress.heldSend,
            composer = textState,
            readChoices = {
                val current = controller.modelSendOwner(textState)
                val ownsPreview = owner == current && current?.target == target?.pubkeyHex?.lowercase()
                if (ownsPreview && sameAttachments()) {
                    mentions?.let {
                        AgentModelPromptChoices(it, controller.modelChangesForPrompt(progress, it))
                    }
                } else {
                    null
                }
            },
            captureOwner = { controller.captureModelSendOwner(textState, captureAttachmentOwner, composerScope) },
        )
    }

/** Captures the exact composer and shelf at Send, including input before recomposition. */
private fun ConversationController.captureModelSendOwner(
    textState: ComposerTextState,
    captureAttachmentOwner: () -> () -> Boolean,
    scope: CoroutineScope,
): (() -> Boolean)? {
    val owner = modelSendOwner(textState) ?: return null
    val sameAttachments = captureAttachmentOwner()
    return { scope.isActive && owner == modelSendOwner(textState) && sameAttachments() }
}

/** Everything outside the outgoing text and model identities that can change who or what a held send reaches. */
private data class ComposerModelSendOwner(
    val account: String?,
    val group: String,
    val runtime: Int,
    val draftRevision: Long,
    val replyVersion: Long,
    val target: String?,
    val roster: Set<String>,
    val direct: Boolean,
)

/** Reads the actual routing state, including changes made before the composer recomposes. */
private fun ConversationController.modelSendOwner(textState: ComposerTextState): ComposerModelSendOwner? {
    val roster = verifiedAgentRoster()
    if (roster == null || !ownsRetainedForegroundPresentation || editingMessageId != null) return null
    return ComposerModelSendOwner(
        account = boundAccountRef,
        group = group.groupIdHex,
        runtime = appState.runtimeGeneration,
        draftRevision = textState.contentGeneration,
        replyVersion = replySelectionVersion,
        target = appState.currentControllerTargetHex(this)?.lowercase(),
        roster = roster,
        direct = isDirectConversation,
    )
}
