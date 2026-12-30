package dev.ipf.whitenoise.android.core.agent

/**
 * MDK's order of one group's rows, for agent items that come from separate reads and so share no page to compare them
 * in: by epoch, then time, then message id. Time alone is not enough, since a clock can go backwards across epochs.
 * Rows whose epoch MDK does not know come first, and rows that only this device has come last.
 */
internal val agentTimelineOrder: Comparator<AgentItem> =
    compareBy<AgentItem> { it.orderClass }
        .thenBy { it.sourceEpoch ?: it.timelineAt }
        .thenBy { it.timelineAt }
        .thenBy { it.rowId }

private val AgentItem.orderClass: Int
    get() =
        when {
            sourceEpoch != null -> 1
            fromGroupMessage -> 0
            else -> 2
        }
