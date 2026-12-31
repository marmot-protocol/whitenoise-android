package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_SESSION_ITEM
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.timelineRowById

/**
 * The turns of a chat that are over although their own rows still read as open, each with the row that ended it: a
 * later turn of its session, or the closed session. They are over for every surface and for sending, also once that
 * row has expired and MDK no longer has it, although MDK then takes the turn for running again. Only [isOver] takes
 * that back, when MDK still has the row. An open chat keeps at most one entry for each turn it has seen open, also
 * while its agent is away.
 */
@Stable
internal class AgentOverTurns {
    private val endedBy = mutableStateMapOf<String, String>()

    /** Whether the turn [rowId] is over. */
    operator fun contains(rowId: String): Boolean = rowId in endedBy

    /**
     * Takes what one agent's [turns], oldest first, and its latest [read] tell: the last turn of each session replaced
     * the others.
     */
    fun learn(
        turns: List<AgentItem>,
        read: AgentSelectorRead?,
    ) {
        val found = read?.turns.orEmpty()
        val all = found.fold(turns) { rows, turn -> rows.withRowsOf(listOf(turn)) }
        all.groupBy { it.namedSession }.values.forEach { rows ->
            val last = rows.lastTurn(found, read)
            // Its order against a turn that is still here can have changed since, as when a first event arrives late.
            if (rows.any { it.rowId == endedBy[last.rowId] }) endedBy.remove(last.rowId)
            learn(rows, last.rowId)
        }
    }

    /** Takes that the row [end] ended the others of these [turns]. */
    fun learn(
        turns: List<AgentItem>,
        end: String,
    ) {
        val over = turns.filter { it.state.isOpen && it.rowId != end && endedBy[it.rowId] != end }
        over.forEach { endedBy[it.rowId] = end }
    }

    /**
     * Whether the turn [rowId], which MDK takes for running, is over all the same. If MDK still has the row that ended
     * it, by [isStored], that one no longer does: it was deleted, a later turn moved to before this one, or the session
     * is open again.
     */
    fun isOver(
        rowId: String,
        isStored: (String) -> Boolean,
    ): Boolean {
        val end = endedBy[rowId] ?: return false
        val stored = isStored(end)
        if (stored && endedBy[rowId] == end) endedBy.remove(rowId)
        return !stored
    }
}

/**
 * Whether the turn of [row], which MDK takes for running, is over all the same. MDK can do so only since the row that
 * ended it has expired and was pruned. Asks [native] whether it still has that one, so it may block.
 */
internal fun ConversationController.isOver(
    native: MarmotInterface,
    row: TimelineMessageRecordFfi,
): Boolean {
    val account = checkNotNull(conversationAccountRef)
    return agentTimeline.sessionReads.over.isOver(row.messageIdHex) { end ->
        native.timelineRowById(account, group.groupIdHex, end) != null
    }
}

/**
 * Notes which of [turns], all of [session], a later turn or the end of the session has ended, as MDK has it now. The
 * row that ended one can be gone at the next look.
 */
internal fun ConversationController.noteOver(
    look: AgentRowLookup.Look,
    turns: List<AgentItem>,
    session: String?,
) {
    val over = agentTimeline.sessionReads.over
    val last = look.newest(AGENT_TURN_ITEM, session) ?: return
    over.learn(turns, last.messageIdHex)
    val running = turns.filter { it.rowId == last.messageIdHex && last.agentItem?.isOpen == true }
    val closed = session?.takeIf { running.isNotEmpty() }?.let { look.newest(AGENT_SESSION_ITEM, it) }
    if (closed?.agentItem?.isOpen == false) over.learn(running, closed.messageIdHex)
}
