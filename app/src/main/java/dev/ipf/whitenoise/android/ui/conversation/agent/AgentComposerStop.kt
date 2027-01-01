package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.agentTimelineOrder
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds

/**
 * The turn each agent works on, which is also the one its Stop means, oldest first, from the [window]'s turns, those
 * [met] anywhere in the chat and each agent's latest read in [reads], both by lowercase key. Of the open [latestTurns]
 * it is the one of the session the agent's details name, so that Stop never means another session while that one works,
 * else the last. One that disappeared by [nowSeconds] does not count, unless the window still shows it, nor one that
 * is [over] by what else the chat has told.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    reads: Map<String, AgentSelectorRead>,
    met: Map<String, List<AgentItem>> = emptyMap(),
    nowSeconds: ULong = 0uL,
    over: AgentOverTurns = AgentOverTurns(),
): List<AgentItem> {
    val loaded = window.mapTo(HashSet()) { it.rowId }
    val known =
        met.values.fold(window.filter(over::accepts)) { rows, turns ->
            rows.withRowsOf(turns.filter(over::accepts))
        }
    val turns = known.groupBy { it.agentPubkeyHex.lowercase() }
    val stops =
        (turns.keys + reads.keys).mapNotNull { agent ->
            val read = reads[agent]
            val latest = turns[agent].orEmpty().latestTurns(read, over).filter { it.state.isOpen }
            val open = latest.filterNot { it in over || it.hasDisappeared(loaded, nowSeconds) }
            val shown = read?.shownSession?.let { name -> open.firstOrNull { it.session == name } }
            shown ?: open.lastOrNull()
        }
    val byRow = stops.associateBy { it.rowId }
    val here = known.mapNotNull { byRow[it.rowId] }
    return here.withRowsOf(stops.filter { it !in here }.sortedWith(agentTimelineOrder))
}

/** Whether this turn has expired by [nowSeconds]. One of the [loaded] rows counts until the chat hides it. */
private fun AgentItem.hasDisappeared(
    loaded: Set<String>,
    nowSeconds: ULong,
): Boolean = rowId !in loaded && isExpired(nowSeconds)

/** The turns among these loaded rows that count, oldest first. */
internal fun List<AgentTimelineRow>.usableTurns(): List<AgentItem> {
    val turns = filter { it.source.isUsableItem(AGENT_TURN_ITEM) }
    return turns.mapNotNull { it.item }
}

/** The loaded turn rows that do not count, such as deleted ones. */
internal fun List<AgentTimelineRow>.unusableTurnIds(): Set<String> {
    val turns = filter { it.source.item.itemType == AGENT_TURN_ITEM }
    return turns.filterNot { it.source.isUsableItem(AGENT_TURN_ITEM) }.mapTo(HashSet()) { it.source.messageId }
}

/**
 * The turns of agents working now, most recent first, from the chat's loaded timeline, the latest turn of each of the
 * chat's agents, which can sit outside that window, and the turns met there or on the activity page before, since an
 * agent may have no other known turn while its reads fail. All callers in a chat get the same ones. A blocked agent has
 * none, nor has one outside the verified roster: it can leave before it reports the end of its turn, which then stays
 * open in the loaded rows. An agent is Working while it has a turn here, also for a viewer who cannot stop it.
 */
@Composable
internal fun rememberWorkingAgentTurns(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<AgentItem> {
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    val sessions = rememberConversationAgentSessions(controller)
    val deadlines =
        remember(sessions) {
            derivedStateOf(structuralEqualityPolicy()) {
                val turns = sessions.reads.values.flatMap { it.turns } + sessions.metTurns.values.flatten()
                turns.mapNotNull { it.expiresAt }.distinct().sorted()
            }
        }.value
    val now = rememberForwardEligibilityNowSeconds(deadlines)
    // Derived from the timeline so an ordinary message does not recompose the composer.
    val merged =
        remember(controller, sessions, now) {
            derivedStateOf(structuralEqualityPolicy()) {
                val timeline = controller.agentTimeline
                val removed = timeline.sessionReads.projectionRemovals
                val windowTurns = timeline.rows.usableTurns().filterNot { it.rowId in removed }
                val roster = controller.verifiedAgentRoster()
                // Turns kept from an earlier read leave with their agent.
                mergeAgentTurns(windowTurns, sessions.reads, sessions.metTurns, now, sessions.overTurns)
                    .filter { roster == null || it.agentPubkeyHex.lowercase() in roster }
                    .filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            }
        }.value
    return rememberEqualInstance(merged.asReversed())
}
