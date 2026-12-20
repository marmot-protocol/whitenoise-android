package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val NOTIFICATION_REPLY_CLIENT_TOKEN_PREFIX = "notif-reply-"

/** Derives a stable, opaque MDK client token (76 ASCII bytes) from a persisted reply [completionKey]. */
internal fun notificationReplyClientToken(completionKey: String): String {
    val hash = sha256(completionKey.toByteArray()).toHex()
    return NOTIFICATION_REPLY_CLIENT_TOKEN_PREFIX + hash
}

internal data class NotificationReplyRecoveryState(
    val boundary: NotificationReplyRecoveryBoundary,
    val scope: String,
    val sequence: Long,
    val committedMessageIdHex: String?,
)

internal data class NotificationReplyRecoverySnapshot(
    val recoveryState: NotificationReplyRecoveryState,
    val nextAttemptBoundary: NotificationReplyRecoveryBoundary?,
)

internal sealed interface NotificationReplyRecoveryLookup {
    data object NotStarted : NotificationReplyRecoveryLookup

    data object Indeterminate : NotificationReplyRecoveryLookup

    /** An in-flight reply that admits with an MDK [clientToken] instead of a legacy timeline boundary. */
    data class TokenAttempt(
        val clientToken: String,
        val committedMessageIdHex: String?,
    ) : NotificationReplyRecoveryLookup

    data class Ready(
        val snapshot: NotificationReplyRecoverySnapshot,
    ) : NotificationReplyRecoveryLookup
}

internal data class NotificationReplyTimelineRecord(
    val timelineAt: ULong,
    val messageIdHex: String,
    val sourceMessageIdHex: String?,
    val direction: String,
    val plaintext: String,
    val recipientConfirmed: Boolean = false,
    val clientToken: String? = null,
)

internal data class NotificationReplyTimelinePage(
    val records: List<NotificationReplyTimelineRecord>,
    val hasMoreAfter: Boolean,
)

internal enum class NotificationReplyCommitProbe {
    Committed,
    NotCommitted,
    Indeterminate,
}

internal enum class NotificationReplySendOutcome {
    /** The lock became active before MDK accepted the reply. */
    BlockedByAppLock,

    Sent,

    /** MDK durably accepted the reply but has not published its event yet. */
    AcceptedPending,
    AlreadyCommitted,
    RetryableFailure,

    /** MDK may still hold a queued token whose engine ownership could not be confirmed before retrying ended. */
    DeliveryNotConfirmed,
    NonRetryableFailure,

    /** A reply queued before the length limit existed exceeds it and was never sent. */
    TooLong,

    /** The reply contains detected private key material and requires in-app confirmation. */
    ContainsSecret,
}

/** Whether [this] reply outcome should retry within the worker attempt budget. */
internal val NotificationReplySendOutcome.isRetryable: Boolean
    get() =
        this == NotificationReplySendOutcome.RetryableFailure ||
            this == NotificationReplySendOutcome.DeliveryNotConfirmed

internal fun NotificationReplyTimelineRecord.cursor(): NotificationReplyRecoveryBoundary =
    NotificationReplyRecoveryBoundary(timelineAt = timelineAt, messageIdHex = messageIdHex)

/** Recovers published replies, requiring saved attempt ownership before relying on a peer receipt. */
internal suspend fun notificationReplyCommitProbe(
    recoveryState: NotificationReplyRecoveryState,
    nextAttemptBoundary: NotificationReplyRecoveryBoundary?,
    text: String,
    loadPage: suspend (after: NotificationReplyRecoveryBoundary, limit: UInt) -> NotificationReplyTimelinePage,
): NotificationReplyCommitProbe {
    val committedMessageId = recoveryState.committedMessageIdHex
    if (committedMessageId != null) {
        return if (MESSAGE_ID.matches(committedMessageId)) {
            NotificationReplyCommitProbe.Committed
        } else {
            NotificationReplyCommitProbe.Indeterminate
        }
    }

    val body = text.trim().takeIf { it.isNotEmpty() } ?: return NotificationReplyCommitProbe.Indeterminate
    val lowerBoundary = recoveryState.boundary
    if (nextAttemptBoundary != null && compareCursor(nextAttemptBoundary, lowerBoundary) <= 0) {
        return NotificationReplyCommitProbe.Indeterminate
    }

    var cursor = lowerBoundary
    while (true) {
        currentCoroutineContext().ensureActive()
        val page = loadPage(cursor, RECOVERY_PAGE_LIMIT)
        val orderedRecords = page.records.sortedWith(compareBy({ it.timelineAt }, { it.messageIdHex }))
        for (record in orderedRecords) {
            val recordCursor = record.cursor()
            if (compareCursor(recordCursor, cursor) <= 0) continue
            if (nextAttemptBoundary != null && compareCursor(recordCursor, nextAttemptBoundary) > 0) {
                return NotificationReplyCommitProbe.NotCommitted
            }
            // Legacy pre-upgrade `sendText` calls never carried a client token, so skip
            // tokenized rows (such as a newer tokenized reply or composer send with identical text).
            if (
                record.clientToken == null &&
                record.direction.equals("sent", ignoreCase = true) &&
                record.plaintext.trim() == body
            ) {
                // A receipt proves delivery of this row, not that this reply attempt created it.
                // Saved attempt-owned message IDs were handled before the content-based lookup.
                return if (record.sourceMessageIdHex == null || record.recipientConfirmed) {
                    NotificationReplyCommitProbe.Indeterminate
                } else {
                    NotificationReplyCommitProbe.Committed
                }
            }
            if (nextAttemptBoundary != null && compareCursor(recordCursor, nextAttemptBoundary) == 0) {
                return NotificationReplyCommitProbe.NotCommitted
            }
        }
        if (!page.hasMoreAfter) return NotificationReplyCommitProbe.NotCommitted
        if (orderedRecords.isEmpty()) return NotificationReplyCommitProbe.Indeterminate

        val nextCursor = orderedRecords.last().cursor()
        if (compareCursor(nextCursor, cursor) <= 0) return NotificationReplyCommitProbe.Indeterminate
        cursor = nextCursor
    }
}

private fun compareCursor(
    left: NotificationReplyRecoveryBoundary,
    right: NotificationReplyRecoveryBoundary,
): Int {
    val timelineComparison = left.timelineAt.compareTo(right.timelineAt)
    return if (timelineComparison != 0) timelineComparison else left.messageIdHex.compareTo(right.messageIdHex)
}

private val MESSAGE_ID = Regex("[0-9a-fA-F]{64}")
private const val RECOVERY_PAGE_LIMIT = 50u
