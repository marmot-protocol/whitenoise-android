package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * Timeline rows the live auto-read lane has handled. It is independent of the
 * read watermark because an open conversation may mark messages read before
 * they are spoken.
 */
internal data class ConversationAutoReadCursor(
    /** Rows loaded when the cursor moved; empty for a conversation opened empty. */
    val handledItemIds: Set<String>,
    /** When the tail row then was recorded; the boundary once no handled row is still loaded. */
    val recordedAt: ULong,
)

internal fun conversationAutoReadCursor(timeline: List<TimelineMessage>): ConversationAutoReadCursor =
    ConversationAutoReadCursor(
        handledItemIds = timeline.mapTo(HashSet()) { it.id },
        recordedAt = timeline.lastOrNull()?.record?.recordedAt ?: 0uL,
    )

/**
 * Rows that arrived after [cursor]: unhandled rows after the first handled row still loaded.
 * Older history loads above that row, so it is never an arrival. A reply that sorts before the
 * reader's pending send, or follows a row that took its confirmed id or expired, still is.
 * When no handled row is left, rows recorded at or after the old tail are arrivals.
 */
internal fun conversationMessagesAfterAutoReadCursor(
    timeline: List<TimelineMessage>,
    cursor: ConversationAutoReadCursor,
): List<TimelineMessage> {
    val handled = cursor.handledItemIds
    val firstHandled = timeline.indexOfFirst { it.id in handled }
    return when {
        firstHandled >= 0 -> timeline.drop(firstHandled + 1).filterNot { it.id in handled }
        handled.isEmpty() -> timeline
        else -> timeline.filter { it.record.recordedAt >= cursor.recordedAt }
    }
}
