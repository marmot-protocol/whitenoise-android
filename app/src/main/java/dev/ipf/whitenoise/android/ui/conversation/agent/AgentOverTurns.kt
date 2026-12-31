package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentRowMoment
import dev.ipf.whitenoise.android.state.AGENT_SESSION_ITEM
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.AgentRowPlace
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.hasTimelineRow

/**
 * The turns of a chat that are over although their own rows still read as open, each with the rows that ended it: the
 * later turns of its session, and the closed session. They are over for every surface and for sending, also once one of
 * those rows has expired and MDK no longer has it, although MDK then takes the turn for running again.
 *
 * Only proof counts, since a running turn taken for ended loses its Stop, while a late Stop for an ended one does
 * nothing. MDK's order in one look through its history is proof, and so are the [moments][AgentRowMoment] of two turns
 * when one is later for certain. An open chat keeps this while it lasts, also while an agent is away.
 */
@Stable
internal class AgentOverTurns {
    /** The rows that ended each turn, and the second each of them landed. */
    private val enders = mutableStateMapOf<String, Map<String, ULong>>()

    /** Whether the turn [rowId] is over. */
    operator fun contains(rowId: String): Boolean = rowId in enders

    /** Takes what one agent's [turns] tell by their moments, wherever each of them was met. */
    @Synchronized
    fun learn(turns: List<AgentItem>) {
        for (turn in turns.filter { it.state.isOpen }) {
            val own = turns.filter { it.namedSession == turn.namedSession && !it.firstEventMissing }
            val later = own.filter { it.moment.isAfter(turn.moment) }
            keep(turn.rowId, enders[turn.rowId].orEmpty() + later.associate { it.rowId to it.timelineAt })
        }
    }

    /**
     * Takes what a look at an agent's [history] tells about the open turns it met and the [known] ones. Rows it did not
     * meet keep what they told, since MDK can have pruned them.
     */
    @Synchronized
    fun learn(
        history: AgentRowLookup,
        known: List<AgentItem>,
    ) {
        val met = history.met.mapTo(HashSet()) { it.messageIdHex }
        for ((turn, ends) in history.endings(known.filter { it.state.isOpen })) {
            keep(turn, enders[turn].orEmpty() - met + ends)
        }
    }

    /** Takes that the turn rows [gone] no longer count, such as deleted ones, so they ended no turn. */
    @Synchronized
    fun drop(gone: Set<String>) {
        for ((turn, ends) in enders.toMap()) keep(turn, ends - gone)
    }

    /**
     * Whether the turn [rowId], which MDK takes for running, is over all the same. A row that ended it and that MDK
     * still has, by [isStored], no longer does: it was deleted, it moved to before this turn, or the session is open
     * again. One that MDK no longer has ended it for good. Nothing changes when [isStored] fails.
     */
    fun isOver(
        rowId: String,
        isStored: (rowId: String, at: ULong) -> Boolean,
    ): Boolean {
        val ends = enders[rowId] ?: return false
        val over = ends.any { (end, at) -> !isStored(end, at) }
        if (!over) synchronized(this) { if (enders[rowId] == ends) enders.remove(rowId) }
        return over
    }

    private fun keep(
        turn: String,
        ends: Map<String, ULong>,
    ) {
        if (ends == enders[turn].orEmpty()) return
        if (ends.isEmpty()) enders -= turn else enders[turn] = ends
    }
}

private val AgentItem.moment: AgentRowMoment get() = AgentRowMoment(sourceEpoch, timelineAt)

private val AgentRowPlace.namedSession: String? get() = session?.takeIf(String::isNotBlank)

/**
 * The rows that ended each open turn met so far and each of the [known] ones, with the second each landed: the later
 * turns of its session, or of any for a turn without one, and the session's newest row when it is closed. MDK's order
 * tells which turns are later. For a known turn that was not met, only the moments can: it may be older than the rows
 * met or have landed among them since.
 */
private fun AgentRowLookup.endings(known: List<AgentItem>): Map<String, Map<String, ULong>> {
    val rows = met
    val turns = rows.filter { it.itemType == AGENT_TURN_ITEM }

    /** A row without its first event moves once that arrives, so it is no proof. */
    fun List<AgentRowPlace>.ending(session: String?): Map<String, ULong> {
        val last = rows.lastOrNull { it.itemType == AGENT_SESSION_ITEM && it.namedSession == session }
        val closed = last?.takeIf { session != null && isClosed(it) }
        val ends = filter { session == null || it.namedSession == session } + listOfNotNull(closed)
        return ends.filterNot { it.firstEventMissing }.associate { it.messageIdHex to it.timelineAt }
    }
    val unmet =
        known.filter { item -> turns.none { it.messageIdHex == item.rowId } }.associate { item ->
            val later = turns.filter { AgentRowMoment(it.epoch, it.timelineAt).isAfter(item.moment) }
            item.rowId to later.ending(item.namedSession)
        }
    val open =
        turns.withIndex().filterNot { (_, turn) -> isClosed(turn) }.associate { (place, turn) ->
            turn.messageIdHex to turns.drop(place + 1).ending(turn.namedSession)
        }
    return unmet + open
}

/**
 * Runs [read] and then notes which open turns have ended, by the rows the look met: these and the [known] ones. It does
 * so for a read that fails too, since a row that it did meet can be gone at the next look.
 */
internal fun <T> AgentRowLookup.Look.noting(
    over: AgentOverTurns,
    known: List<AgentItem>,
    read: AgentRowLookup.Look.() -> T,
): T =
    try {
        read()
    } finally {
        // Before that, a row that has moved can still be kept where it was.
        if (caughtUp) over.learn(history, known)
    }

/**
 * Whether the turn of [row], which MDK takes for running, is over all the same. MDK can do so only since a row that
 * ended it has expired and was pruned. Asks [native] which of those it still has, so it may block, and it fails when
 * that cannot be told.
 */
internal fun ConversationController.isOver(
    native: MarmotInterface,
    row: TimelineMessageRecordFfi,
): Boolean {
    val account = checkNotNull(conversationAccountRef)
    return agentTimeline.sessionReads.over.isOver(row.messageIdHex) { end, at ->
        native.hasTimelineRow(account, group.groupIdHex, end, at)
    }
}
