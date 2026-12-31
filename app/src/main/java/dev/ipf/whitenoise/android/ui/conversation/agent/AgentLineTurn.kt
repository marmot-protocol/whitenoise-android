package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.lastAfter
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentTimelineRow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentTurn
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.timelineRowById
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds

/**
 * The turn whose "Working" line opened Agent details. The agent's Stop there belongs to this turn alone: once it has
 * ended there is none, even while the agent works on another turn, so the details name this one by its start time.
 */
@Immutable
internal data class AgentLineTurn(
    val item: AgentItem,
    val running: Boolean,
    val canStop: Boolean,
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
 * read, or when it fails, the turn counts as running if its latest known copy does, no later turn of its session is
 * known and the agent's latest read did not find it over; sending checks it once more. A turn seen to end or to be
 * replaced stays ended, wherever the rows go. The newest copy of this turn, like the agent's other turns, can be on the
 * activity [page] alone or in the agent's latest read.
 */
@Composable
internal fun rememberAgentLineTurn(
    tapped: AgentItem?,
    controller: ConversationController,
    canSend: Boolean,
    page: AgentPageTurns = AgentPageTurns(),
): AgentLineTurn? {
    tapped ?: return null
    val agent = tapped.agentPubkeyHex
    val sessions = rememberConversationAgentSessions(controller)
    val latest = sessions.read(agent)
    val rows by remember(controller, agent) {
        derivedStateOf {
            controller.agentTimeline.rows.filter {
                it.source.item.itemType == AGENT_TURN_ITEM && it.source.sender.equals(agent, ignoreCase = true)
            }
        }
    }
    val row = rows.firstOrNull { it.source.messageId == tapped.rowId }
    val left = rememberLeftChat(tapped.rowId, row, page)
    val read by key(tapped.rowId) {
        produceState(AgentTurnRead(tapped, running = true), latest, row?.source, left) {
            controller.readTurn(tapped, left)?.let { value = it }
        }
    }
    val pageCopy = page.turns.firstOrNull { it.rowId == tapped.rowId }
    val readTurns = latest.allTurns()
    val readCopies = readTurns.filter { it.rowId == tapped.rowId }
    val seen = remember(tapped.rowId) { mutableStateOf(tapped) }
    val item = (readCopies + listOfNotNull(read.item, row?.item, pageCopy, seen.value)).maxWith(newestCopy)
    if (newestCopy.compare(item, seen.value) > 0) SideEffect { seen.value = item }
    val loaded = rows.mapNotNull { row -> row.item.takeIf { row.source.usable } }
    val onPage = page.turns.filter { it.agentPubkeyHex.equals(agent, ignoreCase = true) }
    // One met before may have replaced this turn and have left the loaded messages since.
    val met = loaded.withRowsOf(onPage).withRowsOf(sessions.metTurns[agent.lowercase()].orEmpty())
    val known = (readTurns + item).fold(met) { all, turn -> all.withRowsOf(listOf(turn)) }
    val replaced = known.replaces(item, latest)
    val now = rememberForwardEligibilityNowSeconds(remember(item.expiresAt) { listOfNotNull(item.expiresAt) })
    // A row can also have moved to where the page does not reach. Its place in the chat or a later read tells.
    val gone = if (row != null) left else item.isExpired(now) || (left && !read.afterLeaving)
    val over = replaced || gone || latest?.hasChecked(item) == true
    val running = read.running && item.state.isOpen && !over
    return AgentLineTurn(
        item = item,
        running = running,
        canStop = canSend && running && controller.allowedAgents(listOf(agent)).isNotEmpty(),
    )
}

/** Every turn this read of the agent found, the shown one last. */
private fun AgentSelectorRead?.allTurns(): List<AgentItem> = this?.let { it.turns + listOfNotNull(it.turn) }.orEmpty()

/**
 * Whether the turn [rowId] has left the chat: its loaded [row] tells, and once that is out of the loaded messages the
 * last it told, or the activity [page].
 */
@Composable
private fun rememberLeftChat(
    rowId: String,
    row: AgentTimelineRow?,
    page: AgentPageTurns,
): Boolean {
    val unusable = remember(rowId) { mutableStateOf(false) }
    if (row != null && unusable.value == row.source.usable) SideEffect { unusable.value = !row.source.usable }
    return if (row != null) !row.source.usable else unusable.value || rowId in page.gone
}

/**
 * Whether one of these turns replaced [item] in its session. When the agent's latest [read] found [item] to be the
 * session's last turn, the turns it looked at did not, wherever they sort: MDK alone knows the order of one moment.
 */
private fun List<AgentItem>.replaces(
    item: AgentItem,
    read: AgentSelectorRead?,
): Boolean {
    val last = read?.turns.orEmpty().any { it.rowId == item.rowId }
    return lastAfter(item) { it.session == item.session && !(last && read?.hasChecked(it) == true) } != null
}

/** Orders copies of one turn. Of those in one version, one that has the turn's first event is newer. */
private val newestCopy = compareBy<AgentItem>({ it.version }, { !it.firstEventMissing })

/**
 * What Agent details says about the turn it was opened for, such as "Working · 14:05". One that was replaced or
 * removed before it reported its end has just ended.
 */
@Composable
internal fun AgentLineTurn.statusText(): String =
    if (running || !item.state.isOpen) timedStatus(item.state) else named(stringResource(R.string.agent_turn_ended))

/** Every line Agent details can show while the turn goes on and ends, with [stops], the words about its Stop. */
@Composable
internal fun AgentLineTurn.statusTexts(stops: List<String>): List<String> {
    val words = stops + stringResource(R.string.agent_turn_ended)
    return (AgentItemState.entries.map { timedStatus(it) } + words.map { named(it) }).distinct()
}

@Composable
private fun AgentLineTurn.timedStatus(state: AgentItemState): String {
    val status = turnStatusText(state, durationMs = null)
    return named(status)
}

/**
 * [words] about this turn with its start time, which tells it from the agent's other turns. The start is unknown, and
 * left out, while the turn's first event is missing.
 */
@Composable
internal fun AgentLineTurn.named(words: String): String {
    if (item.firstEventMissing) return words
    val time = IdentityFormatter.clockTime(item.timelineAt, force24Hour = currentDateTimeDisplay().use24Hour)
    return listOf(words, time).filter(String::isNotEmpty).joinToString(" · ")
}

/**
 * One turn as MDK holds it, also once a newer one replaced it in its session; [item] is null once its row is gone.
 * The read began [afterLeaving] when the row had already left the chat.
 */
private class AgentTurnRead(
    val item: AgentItem?,
    val running: Boolean,
    val afterLeaving: Boolean = false,
)

/** Reads the [shown] turn by the rule that admits its Stop, or gives null when the read fails. */
private suspend fun ConversationController.readTurn(
    shown: AgentItem,
    afterLeaving: Boolean,
): AgentTurnRead? =
    lookUpAgentRows(shown.agentPubkeyHex) {
        currentTurn(shown) to newest(AGENT_TURN_ITEM, shown.session?.takeIf(String::isNotBlank))
    }?.let { (running, last) ->
        runCatchingCancellable {
            // The turn can have ended before a newer one of its session began, which tells how it ended. Its first
            // event can have moved it since it was tapped, so it is read by its ID.
            val row = last?.takeIf { it.messageIdHex == shown.rowId } ?: rowById(shown.rowId)
            val item = row?.takeIf { it.isUsableAgentItem(AGENT_TURN_ITEM) }?.let(agentTimeline::itemFor)
            AgentTurnRead(item, running != null, afterLeaving)
        }.getOrNull()
    }

/** One row of the chat by its ID, wherever it sorts, or null once it is gone. Throws when it cannot be read. */
private suspend fun ConversationController.rowById(rowId: String): TimelineMessageRecordFfi? {
    val account = checkNotNull(conversationAccountRef)
    return appState.marmotIo { timelineRowById(account, group.groupIdHex, rowId) }
}
