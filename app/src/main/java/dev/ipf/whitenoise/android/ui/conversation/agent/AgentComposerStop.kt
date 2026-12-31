package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.agentTimelineOrder
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds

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
 * The turn Stop means for each agent that works on one, oldest first, from the [window]'s turns, those [met] anywhere
 * in the chat and each agent's latest read in [reads], both by lowercase key. Of the open [latestTurns] it is the one
 * of the session the agent's details name, so that Stop never means another session while that one works, else the
 * last. One that disappeared by [nowSeconds] has none, unless the window still shows it.
 */
internal fun mergeAgentTurns(
    window: List<AgentItem>,
    reads: Map<String, AgentSelectorRead>,
    met: Map<String, List<AgentItem>> = emptyMap(),
    nowSeconds: ULong = 0uL,
): List<AgentItem> {
    val loaded = window.mapTo(HashSet()) { it.rowId }
    val known = met.values.fold(window) { rows, turns -> rows.withRowsOf(turns) }
    val turns = known.groupBy { it.agentPubkeyHex.lowercase() }
    val stops =
        (turns.keys + reads.keys).mapNotNull { agent ->
            val read = reads[agent]
            val latest = turns[agent].orEmpty().latestTurns(read).filter { it.state.isOpen }
            val open = latest.filterNot { it.hasDisappeared(loaded, nowSeconds) }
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

/**
 * The rows of the open ones among [items]' turns that have disappeared, by the rule [mergeAgentTurns] has for Stop, so
 * that an agent never reads as working on a turn that expired. MDK can hold such a row much longer.
 */
@Composable
internal fun rememberDisappearedTurns(
    controller: ConversationController,
    items: List<AgentItem>,
): Set<String> {
    val turns = items.filter { it.body is AgentItemBody.Turn && it.state.isOpen }
    val now = rememberForwardEligibilityNowSeconds(turns.mapNotNull { it.expiresAt }.distinct().sorted())
    val loaded by
        remember(controller) {
            derivedStateOf(structuralEqualityPolicy()) {
                val turnsHere = controller.agentTimeline.rows.usableTurns()
                turnsHere.mapTo(HashSet()) { it.rowId }
            }
        }
    return turns.filter { it.hasDisappeared(loaded, now) }.mapTo(HashSet()) { it.rowId }
}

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
 * open in the loaded rows.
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
                val windowTurns = controller.agentTimeline.rows.usableTurns()
                val roster = controller.verifiedAgentRoster()
                // Turns kept from an earlier read leave with their agent.
                mergeAgentTurns(windowTurns, sessions.reads, sessions.metTurns, now)
                    .filter { roster == null || it.agentPubkeyHex.lowercase() in roster }
                    .filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
            }
        }.value
    val canSendControls = controller.canSendAgentControl && !controller.group.pendingConfirmation
    return rememberEqualInstance(composerStopTurns(merged, canSendControls))
}
