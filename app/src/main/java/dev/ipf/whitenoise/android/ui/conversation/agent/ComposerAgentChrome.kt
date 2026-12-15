package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.modelChangesForPrompt
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState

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
    hasPendingAttachments: Boolean,
    onReviewAgentItem: (String) -> Unit,
): ComposerAgentChrome {
    val appState = controller.appState
    val working = rememberWorkingAgentTurns(controller, appState)
    val sessions = rememberComposerModelSessions(controller)
    val progress = rememberAgentRequestProgress(controller)
    val target = activity?.messageTarget?.agent
    val tracksModelChange = progress.trackedModelAgents.isNotEmpty()
    val draft = if (tracksModelChange) textState.valueState.value.text else ""
    val draftMentions = rememberComposerModelMentions(controller, target, draft)
    val canFollowUp = !hasPendingAttachments
    return ComposerAgentChrome(
        status = {
            val waiting = rememberAgentWaitingItems(controller, appState)
            AgentRunningBar(waiting, working, controller, activity, onReviewAgentItem)
            ComposerAgentModelStatus(controller, draftMentions.orEmpty(), sessions, canFollowUp)
        },
        stop = rememberComposerStopAction(working, controller, appState),
        modelGate =
            if (tracksModelChange) {
                ComposerModelGate(progress.heldSend) { outgoing ->
                    val mentions =
                        if (outgoing == draft) {
                            draftMentions
                        } else {
                            rememberComposerModelMentions(controller, target, outgoing)
                        }
                    val changes = mentions?.let { controller.modelChangesForPrompt(progress, it) }
                    changes?.all {
                        val current = sessions[it.target.agent.lowercase()]?.modelSession()
                        it.allowsPrompt(current, allowFollowUp = canFollowUp && changes.size == 1)
                    } == true
                }
            } else {
                null
            },
    )
}
