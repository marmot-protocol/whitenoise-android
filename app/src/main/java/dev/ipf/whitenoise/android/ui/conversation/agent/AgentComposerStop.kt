package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.lastAfter
import dev.ipf.whitenoise.android.core.agent.withRowsOf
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
 * Each agent's turns for Stop. An agent's [latest] turn read from MDK stands for all its known turns, since a turn's
 * row stays where its first event landed and the window may show older history. The newest known copy of that turn
 * counts. A later turn of the same session replaces it, open or not.
 *
 * An agent in [own] shows the session its read turn belongs to. While that session has an open turn, no other session's
 * turn takes its place, so Stop never means a session that is not shown. Otherwise the agent's later turns count too.
 *
 * A read made against the current window, listed by agent in [current], already knows the window's turns, so only turns
 * the activity [page] alone holds can come after it, and of other sessions only the open ones. Any other read was kept
 * while the next one fails or has not yet run. Later is told as in [withRowsOf].
 * Agents not yet read keep their window and page turns, placed first.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    latest: List<AgentItem>,
    current: Set<String> = emptySet(),
    page: List<AgentItem> = emptyList(),
    own: Set<String> = emptySet(),
): List<AgentItem> {
    val known = window.withRowsOf(page)
    val loaded = window.mapTo(HashSet()) { it.rowId }
    val turns = known.groupBy { it.agentPubkeyHex.lowercase() }
    val read =
        latest.map { turn ->
            val agent = turn.agentPubkeyHex.lowercase()
            val all = turns[agent].orEmpty().withRowsOf(listOf(turn))
            val isCurrent = agent in current
            val newest = all.first { it.rowId == turn.rowId }
            val rivals = all.filter { it.rowId == turn.rowId || !isCurrent || it.rowId !in loaded }
            val inSession = rivals.lastAfter(newest) { it.session == turn.session } ?: newest
            if (agent in own && inSession.state.isOpen) {
                inSession
            } else {
                rivals.lastAfter(inSession) { it.state.isOpen || !isCurrent } ?: inSession
            }
        }
    val readAgents = latest.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    return known.filterNot { it.agentPubkeyHex.lowercase() in readAgents } + read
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
                val own = reads.filterValues { it.showsOwnTurn }.keys
                mergeAgentTurns(windowTurns, reads.values.mapNotNull { it.turn }, current, page, own)
                    .filter { roster == null || it.agentPubkeyHex.lowercase() in roster }
                    .filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            }
        }.value
    val canSendControls = controller.canSendAgentControl && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(merged, canSendControls))
}
