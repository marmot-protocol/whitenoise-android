@file:Suppress("MatchingDeclarationName") // The read-state topic owns its visit-start cursor model.

package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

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
    }
}

/**
 * Fixes the visit-start read cursor once, from MDK's first answer when the chat opened without its row, such as an
 * invite fallback opening a joined chat from group details: the first authoritative row, or the chat's read state
 * (no row reads as no saved cursor). Visible reads wait for this cursor, so no answer can echo this visit's own read.
 * Rows already loaded may become due, so deadline watchers and the foreground sweep re-check them.
 */
internal fun ConversationController.captureVisitStartRead(row: ChatListRowFfi?) {
    if (visitStartRead.value != null) return
    visitStartRead.value = row?.let(VisitStartRead::of) ?: VisitStartRead(null, null)
    readAnchorRevision++
    signalForegroundSweepScheduleChanged()
}

/** Establishes MDK's read state for this chat, and fixes the visit-start cursor from it if no row has arrived yet. */
internal suspend fun ConversationController.initializeReadState(account: String) {
    val row =
        runCatchingCancellable {
            appState.marmotIo { initializeChatReadState(account, group.groupIdHex) }
        }.onFailure {
            if (BuildConfig.DEBUG) Log.w("DMConversation", "initialize read state failed", it)
        }.getOrNull()
    captureVisitStartRead(row ?: latestChatListRow)
}

/**
 * Submits the visit's visible cursor to MDK, including a saved cursor with pending manual attention.
 * Successful rows fold monotonically; after failures, only the latest remaining request restores display state.
 * A latest failure clears request dedupe for retry, and cancellation is rethrown. A null success acknowledges
 * this row instance until a new native row arrives. Already-confirmed reads do not restart retention deadlines.
 * Send-time deferral keeps the visit's opening cursor, so only the anchors written after success end it. A chat
 * opened without its row waits for that cursor before its first read, so the read cannot be mistaken for it.
 */
internal suspend fun ConversationController.submitVisibleReadUpTo(
    account: String,
    trimmed: String,
) {
    val visitStart = visitStartRead.value ?: visitStartRead.filterNotNull().first()
    val consumeManualReminder = shouldConsumeManualUnreadReminder(account)
    if (trimmed == lastSubmittedReadMessageId && !consumeManualReminder) return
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
    if (!appState.applyChatListRowFromMarkRead(accountRef, row)) {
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
