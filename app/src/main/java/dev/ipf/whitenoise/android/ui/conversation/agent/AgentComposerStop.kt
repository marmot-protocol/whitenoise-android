package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentTimelineRow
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
 * Each agent's turns for Stop. An agent's [latest] turn read from MDK stands for all its turns up to that one, since a
 * turn's row stays where its first event landed and the window may show older history. From that turn on, in its newest
 * known copy, only each session's last known turn counts. One turn stands for the agent: the open one of its session in
 * [shown], which its details name, so that Stop never means another session while that one works; else the latest open
 * one; else the last.
 *
 * A read made against the current window, listed by agent in [current], already knows the window's turns of its turn's
 * session, so there only turns the activity [page] alone holds can come after it. Any other read was kept while the
 * next one fails or has not yet run. Later is told as in [withRowsOf].
 * Agents not yet read keep their window and page turns, placed first.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    latest: List<AgentItem>,
    current: Set<String> = emptySet(),
    page: List<AgentItem> = emptyList(),
    shown: Map<String, String> = emptyMap(),
): List<AgentItem> {
    val known = window.withRowsOf(page)
    val loaded = window.mapTo(HashSet()) { it.rowId }
    val turns = known.groupBy { it.agentPubkeyHex.lowercase() }
    val read =
        latest.map { turn ->
            val agent = turn.agentPubkeyHex.lowercase()
            val all = turns[agent].orEmpty().withRowsOf(listOf(turn))
            val since =
                all.dropWhile { it.rowId != turn.rowId }.filter {
                    val seen = agent in current && it.rowId in loaded && it.session == turn.session
                    it.rowId == turn.rowId || !seen
                }
            val open = since.asReversed().distinctBy { it.session }.filter { it.state.isOpen }
            val inShown = shown[agent]?.let { session -> open.firstOrNull { it.session == session } }
            inShown ?: open.firstOrNull() ?: since.last()
        }
    val readAgents = latest.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    return known.filterNot { it.agentPubkeyHex.lowercase() in readAgents } + read
}

/** The turns among these loaded rows that count, oldest first. */
internal fun List<AgentTimelineRow>.usableTurns(): List<AgentItem> {
    val turns = filter { it.source.isUsableItem(AGENT_TURN_ITEM) }
    return turns.mapNotNull { it.item }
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
                val windowTurns = controller.agentTimeline.rows.usableTurns()
                // Turns kept from an earlier read leave with their agent.
                val reads = sessions.reads
                val stamp = agentRowStamp(controller.agentTimeline.rows)
                val current = reads.filterValues { it.stamp == stamp }.keys
                val roster = controller.verifiedAgentRoster()
                val shown = reads.mapNotNull { (agent, read) -> read.shownSession?.let { agent to it } }.toMap()
                mergeAgentTurns(windowTurns, reads.values.mapNotNull { it.turn }, current, page, shown)
                    .filter { roster == null || it.agentPubkeyHex.lowercase() in roster }
                    .filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            }
        }.value
    val canSendControls = controller.canSendAgentControl && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(merged, canSendControls))
}
