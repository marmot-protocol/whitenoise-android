package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction

/**
 * The turn the composer's Stop interrupts, or null when the viewer cannot send controls or no agent is working.
 * Each agent counts only its latest turn in [items], which are in timeline order, oldest first; of those still open,
 * the most recent wins.
 */
internal fun composerStopTurn(
    items: List<AgentItem>,
    canSendControls: Boolean,
): AgentItem? =
    items
        .takeIf { canSendControls }
        ?.asReversed()
        ?.filter { it.body is AgentItemBody.Turn }
        ?.distinctBy { it.agentPubkeyHex.lowercase() }
        ?.firstOrNull { it.state.isOpen }

/**
 * Stop for the composer from the turns in the chat's loaded timeline. It sends the turn line's interrupt through the
 * same retained request progress, so the turn line and the composer read Stopping together.
 */
@Composable
internal fun rememberComposerStopAction(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ComposerStopAction? {
    val timeline = controller.timeline
    val turns =
        remember(timeline) {
            timeline.mapNotNull { row ->
                row
                    .takeIf { it.projected?.agentItem?.itemType == "turn" }
                    ?.let { AgentItemReader.read(it.record, it.projected) }
            }
        }
    val canSendControls = controller.canSendMessages && !controller.group.pendingConfirmation
    val turn = composerStopTurn(turns, canSendControls) ?: return null
    val progress = rememberAgentRequestProgress(controller)
    val sender = rememberAgentRequestSender(turn, controller, appState, progress)
    val stopWords = stringResource(R.string.agent_turn_stop)
    return ComposerStopAction(
        agentName = appState.displayNameForAccount(controller.conversationAccountRef, turn.agentPubkeyHex),
        stopping = sender.status != AgentRequestStatus.Idle,
        onStop = { sender.send(AgentRequest.Interrupt(words = stopWords)) },
    )
}
