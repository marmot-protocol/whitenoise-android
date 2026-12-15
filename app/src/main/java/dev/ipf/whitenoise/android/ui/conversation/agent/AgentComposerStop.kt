package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.rememberTimelineDerived

/**
 * Every turn Stop can interrupt, most recent first, or none when the viewer cannot send controls. Each agent counts
 * only its latest turn in [items], which are in timeline order, oldest first; of those, only the open ones remain.
 */
internal fun composerStopTurns(
    items: List<AgentItem>,
    canSendControls: Boolean,
): List<AgentItem> =
    items
        .takeIf { canSendControls }
        ?.asReversed()
        ?.filter { it.body is AgentItemBody.Turn }
        ?.distinctBy { it.agentPubkeyHex.lowercase() }
        ?.filter { it.state.isOpen }
        .orEmpty()

/**
 * Each agent's turns for Stop. An agent's [latest] turn read from MDK, in timeline order, replaces its window turns,
 * since a turn's row stays where its first event landed and the window may show older history. The window's copy of
 * the same row wins when its version is higher. A read made against the current window, listed by agent in [current],
 * is MDK's answer and replaces the agent's window turns whatever their timestamps, since a clock can go backwards
 * across epochs. Any other read was kept while the next one fails or has not yet run, so it gives way to a window turn
 * of its agent on another row that is newer or as new. Agents not yet read keep their window turns, placed first.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    latest: List<AgentItem>,
    current: Set<String> = emptySet(),
): List<AgentItem> {
    val fresh =
        latest.filter { turn ->
            turn.agentPubkeyHex.lowercase() in current ||
                window.none {
                    it.agentPubkeyHex.equals(turn.agentPubkeyHex, true) &&
                        it.rowId != turn.rowId &&
                        it.timelineAt >= turn.timelineAt
                }
        }
    val readAgents = fresh.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    val windowRows = window.associateBy { it.rowId }
    val unread = window.filterNot { it.agentPubkeyHex.lowercase() in readAgents }
    return unread + fresh.map { turn -> windowRows[turn.rowId]?.takeIf { it.version > turn.version } ?: turn }
}

/**
 * The turns of agents working now, most recent first, from the chat's loaded timeline and the latest turn of each of
 * the chat's agents, which can sit outside that window.
 */
@Composable
internal fun rememberWorkingAgentTurns(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<AgentItem> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    val sessions = rememberConversationAgentSessions(controller)
    // Derived from the timeline so an ordinary message does not recompose the composer.
    val merged =
        rememberTimelineDerived(controller, sessions) { timeline ->
            val windowTurns =
                timeline
                    .mapNotNull { row ->
                        row
                            .takeIf { it.projected?.isUsableAgentItem("turn") == true }
                            ?.let { AgentItemReader.read(it.record, it.projected) }
                    }.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            // Turns kept from an earlier read leave with their agent.
            val reads = sessions.reads
            val stamp = agentRowStamp(timeline)
            val current = reads.filterValues { it.stamp == stamp }.keys
            mergeAgentTurns(windowTurns, reads.values.mapNotNull { it.turn }, current)
        }
    val canSendControls = controller.canSendMessages && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(merged, canSendControls))
}

/**
 * Stop for the composer while exactly one agent works. With several, [AgentRunningBar] names each and offers its own
 * Stop, so the disc does not guess. It sends the turn line's interrupt through the same retained request progress, so
 * the turn line and the composer read Stopping together.
 */
@Composable
internal fun rememberComposerStopAction(
    turns: List<AgentItem>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ComposerStopAction? {
    val turn = turns.singleOrNull() ?: return null
    val progress = rememberAgentRequestProgress(controller)
    val sender = rememberAgentRequestSender(turn, controller, appState, progress)
    val stopWords = stringResource(R.string.agent_turn_stop)
    return sender.composerStopAction(
        appState.displayNameForAccount(controller.conversationAccountRef, turn.agentPubkeyHex),
        stopWords,
    )
}

/** The composer shares the turn row’s guard, including its retry after an unanswered interrupt. */
internal fun AgentRequestSender.composerStopAction(
    name: String,
    stopWords: String,
): ComposerStopAction =
    ComposerStopAction(
        agentName = name,
        stopping = status != AgentRequestStatus.Idle,
        noResponse = noResponse,
        onStop = { send(AgentRequest.Interrupt(words = stopWords)) },
    )
