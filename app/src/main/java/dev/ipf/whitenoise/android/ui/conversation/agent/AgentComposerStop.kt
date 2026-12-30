package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance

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
 * These loaded turns with those of the latest activity [page], in the order they began. A turn in both counts once, in
 * its newest version.
 */
internal fun List<AgentItem>.withPageTurns(page: List<AgentItem>): List<AgentItem> {
    if (page.isEmpty()) return this
    val newest = (this + page).groupBy { it.rowId }.values.map { copies -> copies.maxBy { it.version } }
    return newest.sortedBy { it.timelineAt }
}

/**
 * The turns of agents working now, most recent first, from the chat's loaded timeline and the latest turn of each of
 * the chat's agents, which can sit outside that window. Agent details add the turns of their activity [page], since an
 * agent there may have no other known turn while its reads fail. A blocked agent has none, nor has one outside the
 * verified roster: it can leave before it reports the end of its turn, which then stays open in the loaded rows.
 */
@Composable
internal fun rememberWorkingAgentTurns(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    page: List<AgentItem> = emptyList(),
): List<AgentItem> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    val sessions = rememberConversationAgentSessions(controller)
    // Derived from the timeline so an ordinary message does not recompose the composer.
    val merged =
        remember(controller, sessions, page) {
            derivedStateOf(structuralEqualityPolicy()) {
                val windowTurns =
                    controller.agentTimeline.rows
                        .mapNotNull { row -> if (row.source.isUsableItem("turn")) row.item else null }
                // Turns kept from an earlier read leave with their agent.
                val reads = sessions.reads
                val stamp = agentRowStamp(controller.agentTimeline.rows)
                val current = reads.filterValues { it.stamp == stamp }.keys
                val roster = controller.verifiedAgentRoster()
                mergeAgentTurns(windowTurns.withPageTurns(page), reads.values.mapNotNull { it.turn }, current)
                    .filter { roster == null || it.agentPubkeyHex.lowercase() in roster }
                    .filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            }
        }.value
    val canSendControls = controller.canSendAgentControl && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(merged, canSendControls))
}
