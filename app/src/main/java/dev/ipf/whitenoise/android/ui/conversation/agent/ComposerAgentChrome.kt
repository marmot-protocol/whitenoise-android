package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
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
)

/** Supplies the agent status and send actions for one visible conversation composer. */
@Composable
internal fun rememberComposerAgentChrome(
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    textState: ComposerTextState,
    attachments: ConversationComposerAttachments,
    onReviewAgentItem: (String) -> Unit,
): ComposerAgentChrome {
    val working = rememberWorkingAgentTurns(controller, controller.appState)
    val sessions = rememberComposerModelSessions(controller)
    val progress = rememberAgentRequestProgress(controller)
    val composerScope = rememberCoroutineScope()
    DisposableEffect(progress, textState) {
        onDispose { progress.heldSend.clearComposer(textState) }
    }
    val target = activity?.messageTarget?.agent
    val tracksModelChange = progress.trackedModelAgents.isNotEmpty()
    val draft = if (tracksModelChange) textState.valueState.value.text else ""
    val draftMentions = rememberComposerModelMentions(controller, target, draft)
    val canFollowUp = !attachments.hasPending
    return ComposerAgentChrome(
        status = {
            val waiting = rememberAgentWaitingItems(controller, controller.appState)
            AgentRunningBar(waiting, working, controller, activity, onReviewAgentItem)
            ComposerAgentModelStatus(controller, draftMentions.orEmpty(), sessions, canFollowUp)
        },
        stop = rememberComposerStopAction(working, controller, controller.appState),
        modelGate =
            if (tracksModelChange) {
                { outgoing ->
                    val mentions =
                        if (outgoing == draft) {
                            draftMentions
                        } else {
                            rememberComposerModelMentions(controller, target, outgoing)
                        }
                    val changes = mentions?.let { controller.modelChangesForPrompt(progress, it) }
                    val owner = controller.modelSendOwner(textState)
                    val sameAttachments = attachments.captureHeldSendOwner()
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
                        captureOwner = { controller.captureModelSendOwner(textState, attachments, composerScope) },
                    )
                }
            } else {
                null
            },
    )
}

/** Captures the exact composer and shelf at Send, including input before recomposition. */
private fun ConversationController.captureModelSendOwner(
    textState: ComposerTextState,
    attachments: ConversationComposerAttachments,
    scope: CoroutineScope,
): (() -> Boolean)? {
    val owner = modelSendOwner(textState) ?: return null
    val sameAttachments = attachments.captureHeldSendOwner()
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
