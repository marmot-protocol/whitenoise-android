package dev.ipf.whitenoise.android.core.agent

/**
 * MDK's order of one group's rows as far as an item can tell it, for items of separate reads: by epoch, then time, then
 * message id. Time alone is not enough, since a clock can go backwards across epochs. Rows whose epoch MDK does not
 * know come first, and rows that only this device has come last.
 *
 * MDK also puts the rows from before a chat's upgrade ahead of those after it, whatever their epochs, and orders an
 * agent's rows of one moment by their sequence number. The bindings give neither, so rows that share a list keep its
 * order instead; see [withRowsOf].
 */
internal val agentTimelineOrder: Comparator<AgentItem> =
    compareBy<AgentItem> { it.orderClass }
        .thenBy { it.sourceEpoch ?: it.timelineAt }
        .thenBy { it.timelineAt }
        .thenBy { it.rowId }

/**
 * Orders copies of one row. Of those in one version, one that has the row's first event is newer, then one that knows
 * its deadline, which can become known later.
 */
internal val newestAgentCopy: Comparator<AgentItem> =
    compareBy({ it.version }, { !it.firstEventMissing }, { it.expiresAt != null })

/**
 * These rows with those of [other], each list oldest first in MDK's order and both keeping it. A row in both ties the
 * lists together and counts once, as its [newest copy][newestAgentCopy]. Only rows of different lists between such ties
 * are compared by [agentTimelineOrder].
 */
internal fun List<AgentItem>.withRowsOf(other: List<AgentItem>): List<AgentItem> {
    if (other.isEmpty()) return this
    val newest = (this + other).groupBy { it.rowId }.mapValues { (_, copies) -> copies.maxWith(newestAgentCopy) }
    val here = mapTo(HashSet()) { it.rowId }
    val there = other.mapTo(HashSet()) { it.rowId }
    val left = ArrayDeque(this)
    val merged =
        buildList {
            for (row in other) {
                val before =
                    if (row.rowId in here) {
                        left.indexOfFirst { it.rowId == row.rowId } + 1
                    } else {
                        left.takeWhile { it.rowId !in there && agentTimelineOrder.compare(it, row) < 0 }.size
                    }
                repeat(before) { add(left.removeFirst()) }
                if (row.rowId !in here) add(row)
            }
            addAll(left)
        }
    return merged.map { newest.getValue(it.rowId) }
}

private val AgentItem.orderClass: Int
    get() =
        when {
            sourceEpoch != null -> 1
            fromGroupMessage -> 0
            else -> 2
        }

/** Where the row of a turn sits: in its [session] of [agent], by its [epoch] and then the second [at] it landed. */
internal data class AgentTurnPlace(
    val rowId: String,
    val agent: String,
    val session: String?,
    val epoch: ULong?,
    val at: ULong,
) {
    /** Whether this turn began after [other] in the same session. Only MDK can tell for two of one second. */
    fun follows(other: AgentTurnPlace): Boolean {
        val together = agent == other.agent && session == other.session
        return together && compareValuesBy(this, other, { it.epoch }, { it.at }) > 0
    }
}
