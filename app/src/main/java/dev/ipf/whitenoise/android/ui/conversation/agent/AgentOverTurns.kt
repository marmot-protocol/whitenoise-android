package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentTurnPlace
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.timelineRowById

/**
 * The turns of a chat that are over although their own rows still read as open, each with the rows that ended it: the
 * later turns of its session, and the closed session. They are over for every surface and for sending, also once one of
 * those rows has expired and MDK no longer has it, although MDK then takes the turn for running again. The rest only
 * count while they still follow the turn. An open chat keeps an entry for each turn it has seen open, whether on the
 * screen or in a look through MDK's history, also while its agent is away. It also remembers where every turn sat, for
 * an earlier one of the session that it has yet to see.
 */
@Stable
internal class AgentOverTurns {
    private val enders = mutableStateMapOf<String, Set<String>>()

    /** Every turn met so far, open or not. */
    private val places = HashMap<String, AgentTurnPlace>()

    /** Whether the turn [rowId] is over. */
    operator fun contains(rowId: String): Boolean = rowId in enders

    /**
     * Takes the turns [met], of which these are [open]. One met for the first time was ended by the later turns of its
     * session met before it, which MDK may no longer have.
     */
    @Synchronized
    fun meet(
        met: List<AgentTurnPlace>,
        open: Set<String>,
    ) {
        val new = met.filter { places.put(it.rowId, it) == null && it.rowId in open }
        for (turn in new) {
            learn(turn.rowId, places.values.filter { it.follows(turn) }.map { it.rowId }, emptySet())
        }
    }

    /**
     * Takes that the rows [ends] ended the turn [rowId] and that no other of those [present] did. Rows that are not
     * present keep what they told, since MDK can have pruned them.
     */
    @Synchronized
    fun learn(
        rowId: String,
        ends: List<String>,
        present: Set<String>,
    ) {
        val before = enders[rowId]
        val now = before.orEmpty() - present + ends
        if (now.isEmpty()) {
            if (before != null) enders.remove(rowId)
        } else if (now != before) {
            enders[rowId] = now
        }
    }

    /**
     * Takes what one agent's [turns], oldest first, and its latest [read] tell: every turn of a session ended the ones
     * before it.
     */
    fun learn(
        turns: List<AgentItem>,
        read: AgentSelectorRead?,
    ) {
        val found = read?.turns.orEmpty()
        val all = found.fold(turns) { rows, turn -> rows.withRowsOf(listOf(turn)) }
        meet(all.map { it.place() }, all.filter { it.state.isOpen }.mapTo(HashSet()) { it.rowId })
        all.groupBy { it.namedSession }.values.forEach { rows ->
            val last = rows.lastTurn(found, read).rowId
            val order = rows.map { it.rowId } - last + last
            val present = order.toSet()
            rows.filter { it.state.isOpen }.forEach { turn ->
                learn(turn.rowId, order.drop(order.indexOf(turn.rowId) + 1), present)
            }
        }
    }

    /**
     * Whether the turn [rowId], which MDK takes for running, is over all the same. A row that ended it and that MDK
     * still has, by [isStored], no longer does: it was deleted, it moved to before this turn, or the session is open
     * again. One that MDK no longer has ended it for good.
     */
    fun isOver(
        rowId: String,
        isStored: (String) -> Boolean,
    ): Boolean {
        val ends = enders[rowId] ?: return false
        val over = ends.any { !isStored(it) }
        if (!over) synchronized(this) { if (enders[rowId] == ends) enders.remove(rowId) }
        return over
    }
}

/** Where this turn sits. */
private fun AgentItem.place(): AgentTurnPlace {
    val agent = agentPubkeyHex.lowercase()
    return AgentTurnPlace(rowId, agent, namedSession, sourceEpoch, timelineAt)
}

/** Notes which open turns have ended, by the rows that a look at an agent's [history] met: these and [known] ones. */
internal fun ConversationController.noteEnded(
    history: AgentRowLookup,
    known: List<AgentItem>,
) {
    val over = agentTimeline.sessionReads.over
    val (ends, met) = history.endings(known.filter { it.state.isOpen }.associate { it.rowId to it.namedSession })
    over.meet(history.turnPlaces, ends.keys)
    ends.forEach { (turn, rows) -> over.learn(turn, rows, met) }
}

/**
 * Whether the turn of [row], which MDK takes for running, is over all the same. MDK can do so only since a row that
 * ended it has expired and was pruned. Asks [native] which of those it still has, so it may block.
 */
internal fun ConversationController.isOver(
    native: MarmotInterface,
    row: TimelineMessageRecordFfi,
): Boolean {
    val account = checkNotNull(conversationAccountRef)
    val over = agentTimeline.sessionReads.over
    val session = row.agentItem?.session?.takeIf(String::isNotBlank)
    val place = AgentTurnPlace(row.messageIdHex, row.sender.lowercase(), session, row.sourceEpoch, row.timelineAt)
    over.meet(listOf(place), setOf(place.rowId))
    return over.isOver(place.rowId) { end ->
        native.timelineRowById(account, group.groupIdHex, end) != null
    }
}
