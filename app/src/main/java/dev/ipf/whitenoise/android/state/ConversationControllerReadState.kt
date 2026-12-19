@file:Suppress("MatchingDeclarationName") // The read-state topic owns its visit-start cursor model.

package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ConversationOpenReadStateFfi
import dev.ipf.whitenoise.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The native read cursor and its timestamp that a visit's send-time deferral is fixed to. */
internal data class VisitStartRead(
    val messageId: String?,
    val timelineAt: ULong?,
) {
    companion object {
        /** The read cursor [row] reports, with a blank message id treated as none. */
        fun of(row: ChatListRowFfi): VisitStartRead {
            val messageId = row.lastReadMessageIdHex?.takeIf { it.isNotBlank() }
            return VisitStartRead(messageId, row.lastReadTimelineAt)
        }

        /** The read cursor [readState] reports, with a blank message id treated as none. */
        fun of(readState: ConversationOpenReadStateFfi): VisitStartRead {
            val messageId = readState.lastReadMessageIdHex?.takeIf { it.isNotBlank() }
            return VisitStartRead(messageId, readState.lastReadTimelineAt)
        }
    }
}

/**
 * Fixes the visit-start read cursor once, from MDK's first answer when the chat opened without its row, such as an
 * invite fallback opening a joined chat from group details: the first authoritative row, the opened window's
 * initialized read state, or the chat's read-state reply (no row reads as no saved cursor). Visible reads wait for
 * this cursor, so no answer can echo this visit's own read. Rows already loaded may become due, so the timeline,
 * deadline watchers and the foreground sweep re-check them.
 */
internal fun ConversationController.captureVisitStartRead(cursor: VisitStartRead) {
    if (visitStartRead.value != null) return
    visitStartRead.value = cursor
    readAnchorRevision++
    signalForegroundSweepScheduleChanged()
    publishTimelineFromIndexes()
}

/** Fixes the visit-start read cursor from [row], treating a missing row as no saved cursor. */
internal fun ConversationController.captureVisitStartRead(row: ChatListRowFfi?) =
    captureVisitStartRead(row?.let(VisitStartRead::of) ?: VisitStartRead(null, null))

/**
 * Establishes MDK's read state for this chat, and fixes the visit-start cursor from it if no row has arrived yet. A
 * failed answer says nothing about the saved cursor, so it leaves the cursor for the next row or a later attempt.
 */
internal suspend fun ConversationController.initializeReadState(account: String) {
    runCatchingCancellable {
        appState.marmotIo { initializeChatReadState(account, group.groupIdHex) }
    }.onSuccess { row ->
        if (!controllerCleared && !isAccountTeardownRequested()) {
            captureVisitStartRead(row ?: latestChatListRow)
        }
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMConversation", "initialize read state failed", it)
    }
}

/**
 * The visit-start cursor, first awaiting any in-flight initial read-state initialization cancellably so a visible read
 * on an uninitialized chat never creates a watermark before MDK establishes its baseline, then waiting up to
 * [VISIT_START_WAIT_MILLIS] for MDK's first answer and retrying once if needed. Null when MDK still cannot say, so the
 * caller skips this read rather than guess, and a later visible read retries.
 */
private suspend fun ConversationController.awaitVisitStartRead(account: String): VisitStartRead? {
    timelineSession.awaitReadStateInitialization()
    return visitStartRead.value
        ?: withTimeoutOrNull(VISIT_START_WAIT_MILLIS) { visitStartRead.filterNotNull().first() }
        ?: run {
            timelineSession.awaitReadStateInitialization()
            if (visitStartRead.value == null) initializeReadState(account)
            visitStartRead.value
        }
}

/**
 * What a visible read of [trimmed] starts from: the visit-start cursor, and whether the read consumes a manual unread
 * reminder. Null when MDK cannot say the cursor, this chat stopped being visibly read while waiting for it, or the read
 * repeats the last submitted one with no reminder to consume.
 */
private suspend fun ConversationController.visibleReadStart(
    account: String,
    trimmed: String,
): Pair<VisitStartRead, Boolean>? {
    val visitStart = awaitVisitStartRead(account)
    val stillVisible =
        conversationAccountRef == account && appState.isConversationReadVisible(account, group.groupIdHex)
    val consumeManualReminder = shouldConsumeManualUnreadReminder(account)
    val duplicate = trimmed == lastSubmittedReadMessageId && !consumeManualReminder
    return visitStart?.takeIf { stillVisible && !duplicate }?.let { it to consumeManualReminder }
}

private const val VISIT_START_WAIT_MILLIS = 5_000L

/**
 * Submits the visit's visible cursor to MDK, including a saved cursor with pending manual attention.
 * Successful rows fold monotonically; after failures, only the latest remaining request restores display state.
 * A latest failure clears request dedupe for retry, and cancellation is rethrown. A null success acknowledges
 * this row instance until a new native row arrives. Already-confirmed reads do not restart retention deadlines.
 * Send-time deferral keeps the visit's opening cursor, so only the anchors written after success end it. A chat
 * opened without its row waits for that cursor before its first read, so the read cannot be mistaken for it, and
 * submits only if the conversation is still this account's visible chat once the wait ends.
 */
internal suspend fun ConversationController.submitVisibleReadUpTo(
    account: String,
    trimmed: String,
) {
    val (visitStart, consumeManualReminder) = visibleReadStart(account, trimmed) ?: return
    // Confirmed before this visit, not by a native echo of a read whose call was cancelled before anchoring.
    val readWasAlreadyConfirmed = trimmed == visitStart.messageId
    val requestId = ++nextReadRequestId
    lastReadRequestId = requestId
    pendingReadRequestIds += requestId
    lastReadMessageId = trimmed
    lastSubmittedReadMessageId = trimmed
    val markReadResult =
        runCatching {
            appState.marmotIo { markTimelineMessageRead(account, group.groupIdHex, trimmed) }
        }
    appState.retentionWakes.invalidate()
    pendingReadRequestIds -= requestId
    val markReadFailure = markReadResult.exceptionOrNull()
    if (markReadFailure != null) {
        restoreFailedReadRequest(requestId)
        if (markReadFailure is CancellationException) throw markReadFailure
        if (BuildConfig.DEBUG) Log.w("DMConversation", "mark read failed", markReadFailure)
        return
    }
    markReadResult.getOrNull()?.let { row -> foldVisibleReadRow(account, row) }
    if (requestId > lastSuccessfulReadRequestId) {
        lastSuccessfulReadRequestId = requestId
        successfulReadWithoutRow = if (markReadResult.getOrNull() == null) latestChatListRow to trimmed else null
    }
    if (lastReadRequestId == requestId) {
        lastReadMessageId = confirmedReadMessageId()
        lastSubmittedReadMessageId = trimmed
        if (consumeManualReminder) manualUnreadReminderConsumed = true
    }
    // A visit-level attention acknowledgement must not restart an
    // already-confirmed message's disappearing deadline after reopening.
    if (!readWasAlreadyConfirmed) {
        val anchoredAtSeconds = (clockMillis() / 1_000L).toULong()
        anchorReadExpiryUpTo(trimmed, anchoredAtSeconds)
    }
    runCatchingCancellable {
        appState.dismissConversationNotifications(account, group.groupIdHex)
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMConversation", "dismiss read notifications failed", it)
    }
}

/** Restores only the latest failed request; finished requests never regain ownership or suppress retries. */
private fun ConversationController.restoreFailedReadRequest(requestId: Long) {
    if (lastReadRequestId != requestId) return
    lastReadMessageId = confirmedReadMessageId()
    manualUnreadReminderConsumed = false
    lastSubmittedReadMessageId = null
    lastReadRequestId = pendingReadRequestIds.maxOrNull() ?: 0L
}

/** Uses the native cursor, or a successful null-result cursor only while its original row remains current. */
private fun ConversationController.confirmedReadMessageId(): String? =
    successfulReadWithoutRow?.takeIf { it.first === latestChatListRow }?.second
        ?: latestChatListRow?.lastReadMessageIdHex?.takeIf { it.isNotBlank() }

/**
 * Folds MDK's read result into the matching list, or monotonically into this conversation if no list is bound.
 * Out-of-order successes are safe: the monotonic row merge rejects rows that are already superseded.
 */
private fun ConversationController.foldVisibleReadRow(
    accountRef: String,
    row: ChatListRowFfi,
) {
    if (!appState.attachedChatList.applyChatListRowFromMarkRead(accountRef, row)) {
        val folded =
            latestChatListRow?.let { current ->
                reduceSubscriptionChatListRow(current, row, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
            } ?: row
        applyAuthoritativeChatListRow(accountRef, folded)
    }
}

/** Retries an unconsumed native manual reminder only while this account's conversation is visibly owned. */
private fun ConversationController.shouldConsumeManualUnreadReminder(accountRef: String): Boolean =
    !manualUnreadReminderConsumed &&
        appState.hasManualUnreadReminder(accountRef, group.groupIdHex, latestChatListRow)

/**
 * Anchors local disappearing expiry for [messageId] and every older loaded row in display order, then bumps
 * [ConversationController.readAnchorRevision] so open deadline watchers re-evaluate the newly read rows.
 */
private fun ConversationController.anchorReadExpiryUpTo(
    messageId: String,
    anchoredAtSeconds: ULong,
) {
    readAnchorRevision++
    val ordered = loadedTimelineMessagesInDisplayOrder().map { it.record.messageIdHex }
    val upToIdx = ordered.indexOf(messageId)
    if (upToIdx < 0) {
        readAnchoredAtSeconds.putIfAbsent(messageId, anchoredAtSeconds)
        return
    }
    for (index in 0..upToIdx) {
        ordered.getOrNull(index)?.let { readAnchoredAtSeconds.putIfAbsent(it, anchoredAtSeconds) }
    }
}

/**
 * The receipts whose bounded history lookup has already run, so a message that both the notification stream and
 * the runtime event stream report is looked up once. Bounded to the most recent [capacity] claims: an older
 * duplicate looked up again only repeats an idempotent enqueue.
 */
internal class ReceiptClaims(
    private val capacity: Int,
) {
    private val claimed = LinkedHashSet<String>()

    /** Claims [messageIdHex] of [accountRef] for a lookup, returning false when another source already did. */
    fun claim(
        accountRef: String,
        messageIdHex: String,
    ): Boolean =
        synchronized(this) {
            claimed.add(key(accountRef, messageIdHex)).also { added ->
                if (added && claimed.size > capacity) claimed.remove(claimed.first())
            }
        }

    /** Releases a claim whose lookup failed, so a later receipt for the same message can look it up again. */
    fun release(
        accountRef: String,
        messageIdHex: String,
    ) {
        synchronized(this) { claimed.remove(key(accountRef, messageIdHex)) }
    }

    /** One claim per account and case-insensitive message id. */
    private fun key(
        accountRef: String,
        messageIdHex: String,
    ): String = "$accountRef\u0000${messageIdHex.lowercase()}"
}
