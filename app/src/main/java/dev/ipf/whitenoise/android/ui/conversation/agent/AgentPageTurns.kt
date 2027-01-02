package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.retentionDeadlineForSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * The [turns] the chat's latest activity page has held, oldest first, which can be outside the loaded rows, and the
 * turn rows it has shown to be [gone] from the chat.
 */
@Immutable
internal data class AgentPageTurns(
    val turns: List<AgentItem> = emptyList(),
    val gone: Set<String> = emptySet(),
) {
    /**
     * The same after the page shows [items] and the rows [nowGone] have left the chat or no longer count. A turn that
     * newer messages push off the page is kept, so that one seen to end or to be replaced stays so while the agent's
     * reads fail. So is one that expired, in its place. One that left the chat goes, whether or not it was running.
     */
    fun next(
        items: List<AgentItem>,
        nowGone: Set<String>,
    ): AgentPageTurns {
        val onPage = items.filter { it.body is AgentItemBody.Turn }
        val left = gone + nowGone - onPage.mapTo(HashSet()) { it.rowId }
        return AgentPageTurns(onPage.withRowsOf(turns.filterNot { it.rowId in left }), left)
    }
}

/**
 * Tells [sessions] about the turns on each page this window shows, for as long as it runs, so that every agent surface
 * knows them wherever the viewer met them. [onPage] gets the turns told so far, beginning with those of [start], and
 * the page's items. A turn is told again only once its copy changes: a window that lost its stream keeps its last page,
 * which must not bring back a turn the chat has since seen to leave.
 */
internal suspend fun ActivityHistoryWindow.followTurns(
    sessions: ConversationAgentSessions,
    start: AgentPageTurns = AgentPageTurns(),
    onPage: (turns: AgentPageTurns, items: List<AgentItem>) -> Unit = { _, _ -> },
) {
    val controller = sessions.controller
    val pageItems = AgentOverviewPageItems(controller.agentTimeline::itemFor)
    var told = start
    observeOverviewInputs { controller.deletedMessageIds }.collectLatest { shown ->
        val visible = shown.inputs ?: return@collectLatest
        val (items, ordered) =
            withContext(Dispatchers.Default) {
                val inputs = (visible + shown.orderedTurns).distinct()
                val decoded = pageItems.items(inputs, shown.deleted).associateBy { it.rowId }
                val turns = shown.orderedTurns.mapNotNull { decoded[it.rowId] }
                visible.mapNotNull { decoded[it.rowId] } to turns.filter { it.body is AgentItemBody.Turn }
            }
        val turns = told.next(ordered, shown.gone + shown.deleted)
        val new = turns.turns - told.turns.toSet()
        val newlyGone = turns.gone - told.gone
        told = turns
        sessions.learn(new, newlyGone, shown.deadlines, orderedTurns = ordered)
        onPage(turns, items)
    }
}

/**
 * What an activity page gives the overview: its decoder fields, the local deletions, the turn rows now [gone] and the
 * [deadlines] of all that disappear. [orderedTurns] includes expired turns while MDK still returns their rows.
 */
internal data class AgentOverviewPage(
    val inputs: List<AgentItemReader.Input>?,
    val deleted: Set<String>,
    val gone: Set<String> = emptySet(),
    val deadlines: Map<String, ULong> = emptyMap(),
    val orderedTurns: List<AgentItemReader.Input> = emptyList(),
)

/**
 * What an activity window's pages have shown about turn rows that are no longer on them: those [removed] from the chat,
 * unlike the ones newer messages pushed off, and in [deadlines] the unix second at which each disappearing one expires.
 */
internal data class AgentTurnRemovals(
    private val removed: Set<String> = emptySet(),
    val deadlines: Map<String, ULong> = emptyMap(),
) {
    /** The same once [page] has replaced [previous]. */
    fun next(
        previous: TimelinePageFfi?,
        page: TimelinePageFfi,
    ): AgentTurnRemovals {
        val expiring = HashMap(deadlines)
        page.messages.filter { it.isAgentTurn() }.forEach { row ->
            val deadline = retentionDeadlineForSearch(row)
            if (deadline == null) expiring.remove(row.messageIdHex) else expiring[row.messageIdHex] = deadline
        }
        val here = page.messages.mapTo(HashSet()) { it.messageIdHex }
        return AgentTurnRemovals(removed + page.turnsRemovedSince(previous) - here, expiring)
    }

    /**
     * The turn rows that have left the chat, with the page's [unusable] ones. One that expired by [nowMillis] is not
     * among them: it still replaced the turn before it in its session, and every Stop knows its deadline.
     */
    fun gone(
        unusable: Collection<String>,
        nowMillis: Long,
    ): Set<String> {
        val now = (nowMillis.coerceAtLeast(0L) / MILLIS_PER_SECOND).toULong()
        return removed + unusable - deadlines.filterValues { it <= now }.keys
    }
}

/**
 * The turn rows of [previous] that have left the chat, now that this page replaces it. A row missing between two that
 * remain has. One missing at either end can have been pushed off, unless the page reaches the end of the chat there.
 */
internal fun TimelinePageFfi.turnsRemovedSince(previous: TimelinePageFfi?): Set<String> {
    val here = messages.mapTo(HashSet()) { it.messageIdHex }
    val before = previous?.messages.orEmpty()
    val first = before.indexOfFirst { it.messageIdHex in here }
    val last = before.indexOfLast { it.messageIdHex in here }
    val removed =
        before.filterIndexed { place, row ->
            val left =
                when {
                    first < 0 || place < first -> !hasMoreBefore
                    place > last -> !hasMoreAfter
                    else -> row.messageIdHex !in here
                }
            left && row.isAgentTurn()
        }
    return removed.mapTo(HashSet()) { it.messageIdHex }
}

/** True for a turn item's row, whether or not it still counts. */
internal fun TimelineMessageRecordFfi.isAgentTurn(): Boolean = agentItem?.itemType == AGENT_TURN_ITEM

/** Keep only deadlines the completed search could see at its start, without retaining the whole page index. */
internal fun AgentSelectorRead.searchedWith(deadlines: Map<String, ULong>): AgentSelectorRead =
    copy(searchedDeadlines = turns.mapNotNull { turn -> deadlines[turn.rowId]?.let { turn.rowId to it } }.toMap())

/**
 * Activity can date an older published copy while this read is running. Only a search that started with
 * that deadline had a chance to look behind the expired turn.
 */
internal fun AgentSelectorRead.missedExpiry(expiring: Map<String, ULong>): Boolean =
    turns.any { turn ->
        val deadline = expiring[turn.rowId]
        turn.state.isOpen &&
            turn.expiresAt == null &&
            deadline != null &&
            deadline <= since &&
            searchedDeadlines[turn.rowId] != deadline
    }

/** The current Unix time in seconds. */
internal fun unixSecondsNow(): ULong = (System.currentTimeMillis().coerceAtLeast(0L) / MILLIS_PER_SECOND).toULong()

private const val MILLIS_PER_SECOND = 1_000L
