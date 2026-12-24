package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi

/** Orders engine timeline cursors by timestamp and then stable message id. */
internal fun compareTimelineAtMessageIdHex(
    leftAt: ULong,
    leftId: String,
    rightAt: ULong,
    rightId: String,
): Int {
    val atCompare = leftAt.compareTo(rightAt)
    if (atCompare != 0) return atCompare
    return leftId.compareTo(rightId)
}

/** Compares two optional read cursors only when both cursor pairs are complete. */
@Suppress("ReturnCount") // The two incomplete cursor halves are independent invalid states.
internal fun compareOptionalTimelineAtMessageIdHex(
    leftAt: ULong?,
    leftId: String?,
    rightAt: ULong?,
    rightId: String?,
): Int? {
    if (leftAt == null || rightAt == null) return null
    if (leftId == null || rightId == null) return null
    return compareTimelineAtMessageIdHex(leftAt, leftId, rightAt, rightId)
}

/** Keeps the current complete watermark when a mark-read response omits one. */
private fun mergeMarkReadReadWatermark(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
): Pair<ULong?, String?> {
    val incomingAt = incoming.lastReadTimelineAt
    val incomingId = incoming.lastReadMessageIdHex
    if (incomingAt == null || incomingId == null) {
        return current.lastReadTimelineAt to current.lastReadMessageIdHex
    }
    return incomingAt to incomingId
}

/** Outcome of reconciling a synchronous mark-read return row against the in-memory chat-list row. */
internal sealed interface MarkReadChatListRowMerge {
    /** The mark-read cursor was superseded by a newer in-memory read cursor. */
    data object Rejected : MarkReadChatListRowMerge

    /** Deterministically resolved row to fold into the chat list. */
    data class Resolved(
        val row: ChatListRowFfi,
    ) : MarkReadChatListRowMerge

    /**
     * Ordering between the live row and a cross-epoch mark-read result is ambiguous from
     * timestamps alone; refresh via MarmotKit's keyed lookup before replacing [fallback].
     */
    data class RefreshRequired(
        val fallback: ChatListRowFfi,
        val holdVisibleReadUntilFresh: Boolean = false,
    ) : MarkReadChatListRowMerge
}

/**
 * Reconciles a mark-read return row with the in-memory row, retaining the current row
 * when wall time alone cannot establish that the result still applies.
 */
internal fun mergeMarkReadChatListRow(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
): ChatListRowFfi? =
    when (val merge = reconcileMarkReadChatListRow(current, incoming)) {
        MarkReadChatListRowMerge.Rejected -> null
        is MarkReadChatListRowMerge.Resolved -> merge.row
        is MarkReadChatListRowMerge.RefreshRequired -> merge.fallback
    }

/**
 * Classifies how [incoming] (from `markTimelineMessageRead`) reconciles with [current], keeping a
 * newer live-window row that already reflects the committed cursor and flagging ambiguous
 * cross-epoch orderings for a keyed MarmotKit refresh.
 */
internal fun reconcileMarkReadChatListRow(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
): MarkReadChatListRowMerge {
    val readCompare =
        compareOptionalTimelineAtMessageIdHex(
            incoming.lastReadTimelineAt,
            incoming.lastReadMessageIdHex,
            current.lastReadTimelineAt,
            current.lastReadMessageIdHex,
        )
    if (readCompare != null && readCompare < 0) {
        val differentWallTimeAndCursor =
            incoming.lastReadTimelineAt != current.lastReadTimelineAt &&
                !incoming.lastReadMessageIdHex.equals(current.lastReadMessageIdHex, ignoreCase = true)
        val coversSameTail =
            readWatermarkCoversLastMessage(incoming) &&
                incoming.lastMessage?.messageIdHex.equals(current.lastMessage?.messageIdHex, ignoreCase = true)
        val clearsUnread = !hasReadDerivedUnread(incoming) && !incoming.manuallyMarkedUnread
        return if (differentWallTimeAndCursor && coversSameTail && clearsUnread) {
            // Native read order can advance to an earlier wall time. Check the current row before replacing it.
            MarkReadChatListRowMerge.RefreshRequired(current, holdVisibleReadUntilFresh = true)
        } else {
            MarkReadChatListRowMerge.Rejected
        }
    }
    return mergeMarkReadWithAcceptedCursor(current, incoming, readCompare)
}

/** Merges an accepted read cursor without letting a delayed result overwrite a newer window row. */
@Suppress("ReturnCount")
private fun mergeMarkReadWithAcceptedCursor(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
    readCompare: Int?,
): MarkReadChatListRowMerge {
    val incomingLast = incoming.lastMessage
    val currentLast = current.lastMessage
    val (readTimelineAt, readMessageIdHex) = mergeMarkReadReadWatermark(current, incoming)
    if (currentLast != null && incomingLast != null) {
        val lastCompare =
            compareTimelineAtMessageIdHex(
                incomingLast.timelineAt,
                incomingLast.messageIdHex,
                currentLast.timelineAt,
                currentLast.messageIdHex,
            )
        if (lastCompare < 0) {
            return reconcileOlderTimestampIncoming(
                current = current,
                currentLast = currentLast,
                incoming = incoming,
                readCompare = readCompare,
                readTimelineAt = readTimelineAt,
                readMessageIdHex = readMessageIdHex,
            )
        }
    }
    return MarkReadChatListRowMerge.Resolved(
        incoming.copy(
            lastMessage = incoming.lastMessage ?: current.lastMessage,
            lastReadMessageIdHex = readMessageIdHex,
            lastReadTimelineAt = readTimelineAt,
        ),
    )
}

/** Resolves the `incomingLast < currentLast` branch without overwriting newer live-window rows. */
@Suppress("LongParameterList")
private fun reconcileOlderTimestampIncoming(
    current: ChatListRowFfi,
    currentLast: ChatListMessagePreviewFfi,
    incoming: ChatListRowFfi,
    readCompare: Int?,
    readTimelineAt: ULong?,
    readMessageIdHex: String?,
): MarkReadChatListRowMerge {
    val currentWithWatermark =
        reconcileReadDerivedUnread(
            current.copy(
                lastReadMessageIdHex = readMessageIdHex,
                lastReadTimelineAt = readTimelineAt,
            ),
        )
    val incomingCoversCurrentLast =
        incoming.lastReadMessageIdHex?.equals(currentLast.messageIdHex, ignoreCase = true) == true
    val windowMatchesCommittedCursor = readCompare == 0 && !incomingCoversCurrentLast
    val windowKeepsAllUnread =
        current.unreadCount >= incoming.unreadCount &&
            current.unreadMentionCount >= incoming.unreadMentionCount
    return when {
        !hasReadDerivedUnread(incoming) -> MarkReadChatListRowMerge.Resolved(currentWithWatermark)
        windowMatchesCommittedCursor && windowKeepsAllUnread -> MarkReadChatListRowMerge.Resolved(current)
        incomingCoversCurrentLast ->
            MarkReadChatListRowMerge.Resolved(
                incoming.copy(
                    lastReadMessageIdHex = readMessageIdHex,
                    lastReadTimelineAt = readTimelineAt,
                ),
            )
        else -> MarkReadChatListRowMerge.RefreshRequired(currentWithWatermark)
    }
}

/**
 * Whether the row's read cursor matches its latest projected message by exact message ID.
 *
 * Restricting normalization to an exact ID match preserves MDK's authoritative unread and mention
 * fields when a message from a later MLS epoch carries an earlier wall-clock timestamp than the
 * read cursor (#5602).
 */
private fun readWatermarkCoversLastMessage(row: ChatListRowFfi): Boolean {
    val last = row.lastMessage
    val readId = row.lastReadMessageIdHex
    return last != null &&
        readId != null &&
        readId.equals(last.messageIdHex, ignoreCase = true)
}

/** Whether any unread field still claims unread state. */
private fun hasReadDerivedUnread(row: ChatListRowFfi): Boolean =
    when {
        row.unreadCount > 0uL -> true
        row.hasUnread -> true
        row.firstUnreadMessageIdHex != null -> true
        row.unreadMentionCount > 0uL -> true
        else -> row.unreadMention
    }

/** Clears contradictory unread fields when the authoritative watermark covers the last message. */
internal fun reconcileReadDerivedUnread(incoming: ChatListRowFfi): ChatListRowFfi =
    if (readWatermarkCoversLastMessage(incoming) && hasReadDerivedUnread(incoming)) {
        incoming.copy(
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            unreadMentionCount = 0uL,
            unreadMention = false,
        )
    } else {
        incoming
    }

/**
 * Field-wise reducer for live chat-list subscription rows. Subscription rows
 * are ordered full projections, so all non-read fields are authoritative — in
 * particular, a deletion may move [ChatListRowFfi.lastMessage] backwards or to
 * null. Only the read-dependent fields can be stale when a synchronous
 * [markTimelineMessageRead] return races a previously queued subscription row.
 */
internal fun reduceSubscriptionChatListRow(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
    trigger: ChatListUpdateTriggerFfi,
): ChatListRowFfi {
    val incomingReadComplete = incoming.lastReadTimelineAt != null && incoming.lastReadMessageIdHex != null
    val currentReadComplete = current.lastReadTimelineAt != null && current.lastReadMessageIdHex != null
    val incomingReadCompare =
        compareOptionalTimelineAtMessageIdHex(
            incoming.lastReadTimelineAt,
            incoming.lastReadMessageIdHex,
            current.lastReadTimelineAt,
            current.lastReadMessageIdHex,
        )
    val incomingReadTrusted = incomingReadComplete && (!currentReadComplete || incomingReadCompare!! >= 0)
    if (incomingReadTrusted) return reconcileReadDerivedUnread(incoming)

    val newLastMessage = incoming.lastMessage
    val currentLastMessage = current.lastMessage
    val distinctNewLastMessage = observesDistinctNewLastMessage(current, incoming, trigger)
    val advancesLastMessage =
        newLastMessage != null &&
            (
                currentLastMessage == null ||
                    newLastMessage.timelineAt > currentLastMessage.timelineAt ||
                    (distinctNewLastMessage && newLastMessage.timelineAt == currentLastMessage.timelineAt)
            )
    val advancesPastRead =
        newLastMessage != null &&
            (
                !currentReadComplete ||
                    newLastMessage.timelineAt > current.lastReadTimelineAt!! ||
                    (distinctNewLastMessage && newLastMessage.timelineAt == current.lastReadTimelineAt)
            )
    val addsUnread =
        trigger == ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE &&
            advancesLastMessage &&
            advancesPastRead &&
            incoming.unreadCount > current.unreadCount

    val unreadCount =
        if (addsUnread && current.unreadCount != ULong.MAX_VALUE) {
            current.unreadCount + 1uL
        } else {
            current.unreadCount
        }
    val unreadMentionCount =
        if (
            addsUnread &&
            incoming.unreadMentionCount > current.unreadMentionCount &&
            current.unreadMentionCount != ULong.MAX_VALUE
        ) {
            current.unreadMentionCount + 1uL
        } else {
            current.unreadMentionCount
        }
    return incoming.copy(
        lastReadTimelineAt = current.lastReadTimelineAt,
        lastReadMessageIdHex = current.lastReadMessageIdHex,
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex =
            if (addsUnread && current.unreadCount == 0uL) {
                newLastMessage.messageIdHex
            } else {
                current.firstUnreadMessageIdHex
            },
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMentionCount > 0uL,
    )
}
