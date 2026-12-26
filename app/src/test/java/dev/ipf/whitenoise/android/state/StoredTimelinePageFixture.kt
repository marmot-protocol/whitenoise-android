package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi

/** How a fixture answers one timeline read. */
internal typealias TimelineReads = (accountRef: String, query: TimelineMessageQueryFfi) -> TimelinePageFfi

/**
 * This fake with timeline reads answered by [read], whose failures reach the caller as they were thrown. A Java proxy
 * would wrap them, because the interface does not declare the exception MDK throws.
 */
internal fun MarmotInterface.answeringTimelineReads(read: TimelineReads): MarmotInterface =
    object : MarmotInterface by this {
        /** Hands the read to the fixture without the proxy in between. */
        override fun timelineMessages(
            accountRef: String,
            query: TimelineMessageQueryFfi,
        ): TimelinePageFfi = read(accountRef, query)
    }

/** The one page of a chat whose whole stored history is [rows], oldest first. */
internal fun wholeHistory(vararg rows: TimelineMessageRecordFfi): TimelinePageFfi {
    val stored = rows.toList()
    return TimelinePageFfi(messages = stored, hasMoreBefore = false, hasMoreAfter = false)
}

/** Answers [query] with [page], or an exhausted empty page, so recovery probes conclude NotCommitted. */
internal fun storedPage(
    query: TimelineMessageQueryFfi,
    page: TimelinePageFfi?,
): TimelinePageFfi {
    val stored = page ?: wholeHistory()
    requireStoredCursor(query, stored.messages)
    return stored
}

/** Fails as MDK does when [query] pages from a message that is not among the stored [rows]. */
internal fun requireStoredCursor(
    query: TimelineMessageQueryFfi,
    rows: List<TimelineMessageRecordFfi>,
) {
    val cursor = query.beforeMessageId ?: query.afterMessageId ?: return
    if (rows.none { it.messageIdHex.equals(cursor, ignoreCase = true) }) {
        throw MarmotKitException.Runtime("timeline cursor no longer exists; refresh the timeline")
    }
}

/** Answers [query] from the stored [rows], oldest first, honouring its cursor and limit as MDK does. */
internal fun steppedPage(
    query: TimelineMessageQueryFfi,
    rows: List<TimelineMessageRecordFfi>,
): TimelinePageFfi {
    requireStoredCursor(query, rows)
    val before = query.beforeMessageId?.let { cursor -> rows.takeWhile { it.messageIdHex != cursor } }
    val after = query.afterMessageId?.let { cursor -> rows.dropWhile { it.messageIdHex != cursor }.drop(1) }
    val limit = query.limit?.toInt() ?: rows.size
    val page = after?.take(limit) ?: (before ?: rows).takeLast(limit)
    return TimelinePageFfi(messages = page, hasMoreBefore = false, hasMoreAfter = false)
}
