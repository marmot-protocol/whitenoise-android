package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isCurrentTurn
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay

/**
 * The turn whose "Working" line opened Agent details. The agent's Stop there belongs to this turn alone: once it has
 * ended there is none, even while the agent works on another turn.
 */
@Immutable
internal data class AgentLineTurn(
    val item: AgentItem,
    val running: Boolean,
    val canStop: Boolean,
    /** Whether the details name this turn by its start time, because the agent works on another one too. */
    val showsTime: Boolean,
)

/** The turn Agent details was opened for; null when it was opened for an agent, from the menu or Chat details. */
internal val LocalAgentLineTurn = compositionLocalOf<AgentLineTurn?> { null }

/** The turn Agent details was opened for, when it is one of [agentPubkeyHex]'s. */
@Composable
internal fun currentAgentLineTurn(agentPubkeyHex: String): AgentLineTurn? =
    LocalAgentLineTurn.current?.takeIf { it.item.agentPubkeyHex.equals(agentPubkeyHex, ignoreCase = true) }

/**
 * Follows the [tapped] turn, or gives null without one. The row can be outside the loaded timeline, and an agent's
 * latest read names only one of its turns, so this turn is read from MDK whenever the agent's turns change. Until that
 * read, or when it fails, the turn counts as running if its latest known copy does; sending checks it once more.
 */
@Composable
internal fun rememberAgentLineTurn(
    tapped: AgentItem?,
    controller: ConversationController,
    canSend: Boolean,
): AgentLineTurn? {
    tapped ?: return null
    val agent = tapped.agentPubkeyHex
    val latest = rememberConversationAgentSessions(controller).read(agent)
    val rows by remember(controller, agent) {
        derivedStateOf {
            controller.agentTimeline.rows.filter {
                it.source.item.itemType == AGENT_TURN_ITEM && it.source.sender.equals(agent, ignoreCase = true)
            }
        }
    }
    val row = rows.firstOrNull { it.source.messageId == tapped.rowId }
    val read by key(tapped.rowId) {
        produceState(AgentTurnRead(tapped, running = true), latest, row?.source) {
            controller.readTurn(tapped)?.let { value = it }
        }
    }
    val item = listOfNotNull(read.item, row?.item, tapped).maxBy { it.version }
    val running = read.running && item.state.isOpen && row?.source?.usable != false
    val open = rows.openTurns() + listOfNotNull(latest?.turn?.takeIf { it.state.isOpen })
    val worksOnAnother = open.any { it.rowId != item.rowId }
    return AgentLineTurn(
        item = item,
        running = running,
        canStop = canSend && running && controller.allowedAgents(listOf(agent)).isNotEmpty(),
        showsTime = worksOnAnother && (running || !item.state.isOpen),
    )
}

/** What Agent details says about the turn it was opened for, such as "Working · 14:05", or null when it needs not. */
@Composable
internal fun AgentLineTurn.statusText(): String? = if (showsTime) timedStatus(item.state) else null

/** Every line [statusText] can give while the turn goes on and ends. */
@Composable
internal fun AgentLineTurn.statusTexts(): List<String> = AgentItemState.entries.map { timedStatus(it) }.distinct()

@Composable
private fun AgentLineTurn.timedStatus(state: AgentItemState): String {
    val time = IdentityFormatter.clockTime(item.timelineAt, force24Hour = currentDateTimeDisplay().use24Hour)
    return listOf(turnStatusText(state, durationMs = null), time).filter(String::isNotEmpty).joinToString(" · ")
}

/** Each session's newest loaded turn, if it is open. An older one there was replaced without saying it ended. */
private fun List<AgentTimelineRow>.openTurns(): List<AgentItem> =
    asReversed()
        .mapNotNull { row -> row.item.takeIf { row.source.usable } }
        .distinctBy { it.session }
        .filter { it.state.isOpen }

/** One turn as MDK holds it; [item] is null once its row is gone or a newer turn replaced it in its session. */
private class AgentTurnRead(
    val item: AgentItem?,
    val running: Boolean,
)

/** Reads the [shown] turn by the rule that admits its Stop, or gives null when the read fails. */
private suspend fun ConversationController.readTurn(shown: AgentItem): AgentTurnRead? =
    lookUpAgentRows(shown.agentPubkeyHex) {
        val running = isCurrentTurn(shown)
        val row = newest(AGENT_TURN_ITEM, shown.session?.takeIf(String::isNotBlank))
        AgentTurnRead(row?.takeIf { it.messageIdHex == shown.rowId }?.let(agentTimeline::itemFor), running)
    }
