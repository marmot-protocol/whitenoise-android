package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * Tail position the live auto-read lane has handled. It is independent of the
 * read watermark because an open conversation may mark messages read before
 * they are spoken.
 */
internal data class ConversationAutoReadCursor(
    val timelineItemId: String?,
    val timelineOrder: ULong,
    /** Rows loaded when the cursor moved, so it still anchors when its tail row is replaced or removed. */
    val handledItemIds: Set<String> = setOfNotNull(timelineItemId),
)

internal fun conversationAutoReadCursor(timeline: List<TimelineMessage>): ConversationAutoReadCursor {
    val tail = timeline.lastOrNull()
    return ConversationAutoReadCursor(
        timelineItemId = tail?.id,
        timelineOrder = tail?.timelineOrder ?: 0uL,
        handledItemIds = timeline.mapTo(HashSet()) { it.id },
    )
}

/**
 * Rows that arrived after [cursor]. Exact item identity is preferred while the
 * anchor remains loaded. When it is gone, for example a sent message that took its
 * confirmed id or a row that expired, the last row still loaded from the handled
 * window anchors instead. Timeline order keeps the cursor usable if the bounded
 * window trims every handled row while arrivals are held.
 */
internal fun conversationMessagesAfterAutoReadCursor(
    timeline: List<TimelineMessage>,
    cursor: ConversationAutoReadCursor,
): List<TimelineMessage> {
    val tailIndex = cursor.timelineItemId?.let { id -> timeline.indexOfFirst { it.id == id } } ?: -1
    val anchorIndex = if (tailIndex >= 0) tailIndex else timeline.indexOfLast { it.id in cursor.handledItemIds }
    return when {
        anchorIndex >= 0 -> timeline.drop(anchorIndex + 1)
        cursor.timelineItemId == null -> timeline
        cursor.timelineOrder == 0uL -> emptyList()
        else -> timeline.filter { it.timelineOrder > cursor.timelineOrder }
    }
}
