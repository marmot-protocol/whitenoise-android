package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

private val MessageIdPattern = Regex("[0-9a-fA-F]{64}")

/**
 * One group row's full inner-event tags, which conversation-window rows omit for chat messages. Null when the row
 * is gone, not yet stored or unreadable.
 */
internal fun MarmotInterface.timelineRowTags(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): List<MessageTagFfi>? =
    try {
        timelineRowById(account, groupIdHex, messageIdHex)?.tags
    } catch (_: MarmotKitException) {
        null
    }

/** Result of looking up one timeline row by id when callers distinguish confirmed absence from an untyped error. */
internal sealed interface TimelineRowLookup {
    /** Row exists in storage. */
    data class Found(
        val row: TimelineMessageRecordFfi,
    ) : TimelineRowLookup

    /** Message id is malformed or storage cleanly confirmed no such row exists. */
    data object Absent : TimelineRowLookup

    /** MDK returned an untyped [MarmotKitException.Runtime], which covers both missing cursors and transient faults. */
    data object Ambiguous : TimelineRowLookup
}

/**
 * Looks up one group row by id while preserving whether an absence was confirmed or came from an untyped
 * [MarmotKitException.Runtime]. Typed failures such as busy, closed or full storage still throw.
 */
internal fun MarmotInterface.lookupTimelineRowById(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): TimelineRowLookup {
    if (!MessageIdPattern.matches(messageIdHex)) {
        return TimelineRowLookup.Absent
    }
    return try {
        steppedTimelineRow(account, groupIdHex, messageIdHex)
    } catch (_: MarmotKitException.Runtime) {
        TimelineRowLookup.Ambiguous
    }
}

/**
 * One group row by its id, however old it is. MarmotKit exposes no read by id, so this steps to the row through its
 * neighbours: group cursors are indexed and exclude the cursor row itself. Null when the row is gone or not yet
 * stored. A cursor on such a row fails in MDK, which reports it as an untyped
 * [MarmotKitException.Runtime] and not as an empty page. Every fault without a type of its own arrives the same way,
 * such as corrupt storage, so it reads as an absent row too. Typed failures, such as busy, closed or full storage,
 * throw.
 */
internal fun MarmotInterface.timelineRowById(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): TimelineMessageRecordFfi? {
    val lookup = lookupTimelineRowById(account, groupIdHex, messageIdHex)
    return (lookup as? TimelineRowLookup.Found)?.row
}

/**
 * Whether MDK still has the row [messageIdHex] that landed in second [at]. The lookup by ID reads as an absent row when
 * it fails, so only a read of that second, which throws when it fails, shows that the row is gone.
 */
internal fun MarmotInterface.hasTimelineRow(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
    at: ULong,
): Boolean {
    if (timelineRowById(account, groupIdHex, messageIdHex) != null) return true
    var before: TimelineMessageRecordFfi? = null
    do {
        val newest =
            TimelineMessageQueryFfi.page(groupIdHex, null, null, null, null, null, CONVERSATION_WINDOW_MAX_ROWS)
        val second = newest.copy(since = at, until = at + 1uL)
        val page =
            timelineMessages(account, second.copy(before = before?.timelineAt, beforeMessageId = before?.messageIdHex))
        if (page.messages.any { it.messageIdHex == messageIdHex }) return true
        before = page.messages.firstOrNull()
    } while (before != null && page.hasMoreBefore)
    return false
}

/** Steps to the row through its neighbours for [timelineRowById]; a cursor on an absent row throws. */
private fun MarmotInterface.steppedTimelineRow(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): TimelineRowLookup {
    /** The single row next to [cursor] in this group, or the newest row when [cursor] is null. */
    fun adjacent(cursor: TimelineCursor?): TimelineMessageRecordFfi? {
        val query =
            TimelineMessageQueryFfi.page(
                groupIdHex = groupIdHex,
                search = null,
                // Group cursors are ordered by message id; the timestamp only has to be present.
                before = 0uL.takeIf { cursor is TimelineCursor.Before },
                beforeMessageId = (cursor as? TimelineCursor.Before)?.messageIdHex,
                after = 0uL.takeIf { cursor is TimelineCursor.After },
                afterMessageId = (cursor as? TimelineCursor.After)?.messageIdHex,
                limit = 1u,
            )
        val rows = timelineMessages(account, query).messages
        return if (cursor is TimelineCursor.After) rows.firstOrNull() else rows.lastOrNull()
    }

    val previous = adjacent(TimelineCursor.Before(messageIdHex))
    val row =
        if (previous != null) {
            adjacent(TimelineCursor.After(previous.messageIdHex))
        } else {
            val next = adjacent(TimelineCursor.After(messageIdHex))
            adjacent(next?.let { TimelineCursor.Before(it.messageIdHex) })
        }
    return when {
        row == null -> TimelineRowLookup.Absent
        row.messageIdHex.equals(messageIdHex, ignoreCase = true) -> TimelineRowLookup.Found(row)
        else -> TimelineRowLookup.Ambiguous
    }
}

private sealed interface TimelineCursor {
    val messageIdHex: String

    data class Before(
        override val messageIdHex: String,
    ) : TimelineCursor

    data class After(
        override val messageIdHex: String,
    ) : TimelineCursor
}
