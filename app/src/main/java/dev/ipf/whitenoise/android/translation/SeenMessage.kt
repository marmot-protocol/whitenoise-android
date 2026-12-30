package dev.ipf.whitenoise.android.translation

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.FOREGROUND_SWEEP_MAX_DELAY_MS
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationSearchPageDirection
import dev.ipf.whitenoise.android.state.retainedRowExpiryDeadlineMillis
import dev.ipf.whitenoise.android.ui.conversation.messages.isDisappearingTimelineMessage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/**
 * Where a loaded message stood in the conversation, and when it disappears if it does. A row that is missing later is
 * judged by this, because the loaded rows alone cannot tell a row that paging dropped from a message that is gone.
 */
internal data class SeenMessage(
    val timelineAt: ULong,
    val disappearsAtMillis: Long?,
)

/**
 * What to remember of the loaded [row], or null when nothing of it may outlive the row: it has no place in history
 * yet, or it is a disappearing message whose deadline is not known.
 */
internal fun ConversationController.seenMessage(row: TimelineMessage): SeenMessage? {
    val timelineAt = row.projected?.timelineAt ?: return null
    if (!isDisappearingTimelineMessage(row)) return SeenMessage(timelineAt, disappearsAtMillis = null)
    return retainedRowExpiryDeadlineMillis(row.record.messageIdHex)?.let { SeenMessage(timelineAt, it) }
}

/** Waits until the conversation's clock reaches [deadline]. */
internal suspend fun ConversationController.awaitClock(deadline: Long) {
    while (clockMillis() < deadline) {
        // The wait does not follow a changed wall clock, so it looks again at the pace of the timeline's sweep.
        delay((deadline - clockMillis()).coerceAtMost(FOREGROUND_SWEEP_MAX_DELAY_MS))
    }
}

/**
 * Waits for the end of a message that left the loaded rows: the deadline it had when last [seen], no time at all when
 * that is not known, and without end when the message does not disappear.
 */
internal suspend fun ConversationController.awaitEndOutside(seen: SeenMessage?) {
    if (seen != null) awaitClock(seen.disappearsAtMillis ?: awaitCancellation())
}

/** The stretch of history the loaded rows cover, and whether more of it lies beyond either end. */
internal class LoadedSpan(
    private val oldest: TimelineMessageRecordFfi,
    private val newest: TimelineMessageRecordFfi,
    private val hasMoreBefore: Boolean,
    private val hasMoreAfter: Boolean,
) {
    /**
     * Whether a message that stood at [timelineAt] can still exist outside the loaded rows. They have no gaps, so a
     * message missing between them, or beyond an end without more history, is gone.
     */
    fun canStillExistOutside(
        messageId: String,
        timelineAt: ULong,
    ): Boolean =
        conversationSearchPageDirection(
            match = ConversationSearchMatch(messageId, timelineAt),
            oldestTimelineAt = oldest.timelineAt,
            oldestMessageId = oldest.messageIdHex,
            newestTimelineAt = newest.timelineAt,
            newestMessageId = newest.messageIdHex,
            hasMoreBefore = hasMoreBefore,
            hasMoreAfter = hasMoreAfter,
        ) != null
}

/** The stretch covered now, or null while nothing is loaded. */
internal fun ConversationController.loadedSpan(): LoadedSpan? {
    val order = compareBy<TimelineMessageRecordFfi>({ it.timelineAt }, { it.messageIdHex })
    val oldest = timelineRecords.values.minWithOrNull(order) ?: return null
    return LoadedSpan(oldest, timelineRecords.values.maxWith(order), hasMoreBefore, hasMoreAfter)
}

/** Why the conversation gives up a translation, or lets it wait outside the loaded rows. */
internal enum class TranslationDiscardReason {
    /** Paging dropped the row. Its message can still exist where nothing is loaded. */
    LEFT_WINDOW,

    /** The row is not loaded, and nothing shows that its message still exists elsewhere. */
    MISSING,

    /** The message was removed, expired or edited, or the transcript is gone. */
    INVALIDATED,
}

/** Why the row [messageId] is not in the timeline, judged by where it was last [seen] and what is loaded now. */
internal fun ConversationController.missingRowReason(
    messageId: String,
    seen: SeenMessage?,
    span: Lazy<LoadedSpan?>,
): TranslationDiscardReason {
    val expired = seen?.disappearsAtMillis?.let { clockMillis() >= it } == true
    return when {
        expired || isRetainedRowGone(messageId) -> TranslationDiscardReason.INVALIDATED
        seen == null -> TranslationDiscardReason.MISSING
        retainsTimelineRecord(messageId) -> TranslationDiscardReason.LEFT_WINDOW
        span.value?.canStillExistOutside(messageId, seen.timelineAt) == true -> TranslationDiscardReason.LEFT_WINDOW
        else -> TranslationDiscardReason.MISSING
    }
}
