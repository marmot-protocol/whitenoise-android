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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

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
    val consumeManualReminder =
        !manualUnreadReminderConsumed && appState.hasManualUnreadReminder(account, group.groupIdHex, latestChatListRow)
    val duplicate = trimmed == lastSubmittedReadMessageId && !consumeManualReminder
    return visitStart?.takeIf { stillVisible && !duplicate }?.let { it to consumeManualReminder }
}

private const val VISIT_START_WAIT_MILLIS = 5_000L

/**
 * Admits the visit's visible cursor without waiting for MDK to commit it. The returned commit can be awaited
 * by callers that need settlement. Optimistic message IDs and hidden conversations cannot start a native read.
 */
internal suspend fun ConversationController.enqueueVisibleReadUpTo(messageId: String): Deferred<Unit>? {
    val trimmed = messageId.takeIf(ConversationController.HEX_MESSAGE_ID::matches) ?: return null
    val account = conversationAccountRef ?: return null
    if (!appState.isConversationReadVisible(account, group.groupIdHex)) return null
    return submitVisibleReadUpTo(account, trimmed)
}

/**
 * Submits the visit's visible cursor to MDK, including a saved cursor with pending manual attention.
 * Successful rows fold monotonically; after failures, only the latest remaining request restores display state.
 * A latest failure clears request dedupe for retry, and cancellation is rethrown. A null success acknowledges
 * this row instance until a new native row arrives. Already-confirmed reads do not restart retention deadlines.
 * Send-time deferral keeps the visit's opening cursor, so only the anchors written after success end it. A chat
 * opened without its row waits for that cursor before its first read, so the read cannot be mistaken for it, and
 * submits only if the conversation is still this account's visible chat once the wait ends.
 *
 * Once admitted, the native commit runs on [WhiteNoiseAppState.mutationsScope] with a presentation-only
 * chat-list overlay so backing out of the chat while MDK is still committing neither cancels the read nor
 * leaves the chat list showing stale unread state. Genuine failures retire the overlay and restore state.
 */
private suspend fun ConversationController.submitVisibleReadUpTo(
    account: String,
    trimmed: String,
): Deferred<Unit>? {
    val (visitStart, consumeManualReminder) = visibleReadStart(account, trimmed) ?: return null
    val readWasAlreadyConfirmed = trimmed == visitStart.messageId
    val runtimeGeneration = appState.runtimeGeneration
    val capturedRuntime = appState.marmotOrNull()
    // Capture the dismissal cutoff while the conversation is still visibly open so cards posted after Back survive.
    val dismissal = appState.localNotificationPresenter.captureConversationDismissal(account, group.groupIdHex)
    val optimisticIntent =
        appState.attachedChatList.beginVisibleReadIntent(
            accountRef = account,
            runtimeGeneration = runtimeGeneration,
            groupIdHex = group.groupIdHex,
            readMessageIdHex = trimmed,
            clearsManualUnread = true,
        )
    val requestId = ++nextReadRequestId
    lastReadRequestId = requestId
    pendingReadRequestIds += requestId
    lastReadMessageId = trimmed
    lastSubmittedReadMessageId = trimmed
    return appState.mutationsScope.async(
        context = visibleReadCommitContext(coroutineContext),
        start = CoroutineStart.UNDISPATCHED,
    ) {
        optimisticIntent.commitJob = coroutineContext[Job]
        var settled = false
        try {
            val markReadResult =
                runCatching {
                    appState.marmotIo {
                        val runtimeCurrent =
                            appState.runtimeGeneration == runtimeGeneration &&
                                (capturedRuntime == null || this === capturedRuntime)
                        if (runtimeCurrent) {
                            AdmittedChatListAction(markTimelineMessageRead(account, group.groupIdHex, trimmed))
                        } else {
                            null
                        }
                    }
                }
            settled =
                settleVisibleReadCommit(
                    account = account,
                    runtimeGeneration = runtimeGeneration,
                    trimmed = trimmed,
                    requestId = requestId,
                    readWasAlreadyConfirmed = readWasAlreadyConfirmed,
                    consumeManualReminder = consumeManualReminder,
                    markReadResult = markReadResult,
                )
        } finally {
            appState.attachedChatList.finishVisibleReadIntent(optimisticIntent, appState, settled)
        }
        if (settled) appState.dismissCapturedVisibleReadNotifications(dismissal, runtimeGeneration)
    }
}

/** Applies the state outcome of one visible read commit, fenced by [runtimeGeneration]. */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun ConversationController.settleVisibleReadCommit(
    account: String,
    runtimeGeneration: Int,
    trimmed: String,
    requestId: Long,
    readWasAlreadyConfirmed: Boolean,
    consumeManualReminder: Boolean,
    markReadResult: Result<AdmittedChatListAction<ChatListRowFfi?>?>,
): Boolean {
    pendingReadRequestIds -= requestId
    val runtimeCurrent = appState.runtimeGeneration == runtimeGeneration
    val markReadFailure = markReadResult.exceptionOrNull()
    if (markReadFailure != null) {
        if (runtimeCurrent) {
            appState.retentionWakes.invalidate()
            restoreFailedReadRequest(requestId)
            if (BuildConfig.DEBUG) Log.w("DMConversation", "mark read failed", markReadFailure)
        }
        if (markReadFailure is CancellationException) throw markReadFailure
        return false
    }
    if (!runtimeCurrent) return false
    val admitted = markReadResult.getOrNull()
    if (admitted == null) {
        restoreFailedReadRequest(requestId)
        return false
    }
    appState.retentionWakes.invalidate()
    val rowLookup =
        applySuccessfulVisibleRead(
            accountRef = account,
            row = admitted.value,
            requestId = requestId,
            trimmed = trimmed,
            readWasAlreadyConfirmed = readWasAlreadyConfirmed,
            consumeManualReminder = consumeManualReminder,
        )
    // A native read already succeeded. Limit how long its presentation lookup can hold later list actions.
    if (rowLookup != null) {
        withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) { rowLookup.join() }
    }
    if (appState.runtimeGeneration != runtimeGeneration) return false
    if (rowLookup != null && !controllerCleared && lastReadRequestId == requestId) {
        lastReadMessageId = confirmedReadMessageId
    }
    return true
}

/** Restores only the latest failed request; finished requests never regain ownership or suppress retries. */
private fun ConversationController.restoreFailedReadRequest(requestId: Long) {
    if (controllerCleared || lastReadRequestId != requestId) return
    lastReadMessageId = confirmedReadMessageId
    manualUnreadReminderConsumed = false
    lastSubmittedReadMessageId = null
    lastReadRequestId = pendingReadRequestIds.maxOrNull() ?: 0L
}

/** Uses the native cursor, or a successful null-result cursor only while its original row remains current. */
private val ConversationController.confirmedReadMessageId: String?
    get() =
        successfulReadWithoutRow?.takeIf { it.first === latestChatListRow }?.second
            ?: latestChatListRow?.lastReadMessageIdHex?.takeIf { it.isNotBlank() }

/**
 * Records native success and folds the row into the matching list, or the conversation if no list is bound. A row
 * delivered after a newer read succeeded is dropped.
 * Returns the lookup needed before retiring the visible overlay for a lower-wall same-tail result.
 */
@Suppress("LongParameterList")
private fun ConversationController.applySuccessfulVisibleRead(
    accountRef: String,
    row: ChatListRowFfi?,
    requestId: Long,
    trimmed: String,
    readWasAlreadyConfirmed: Boolean,
    consumeManualReminder: Boolean,
): Job? {
    // Request order normally matches commit order, but results may be delivered out of order, and an older row would
    // bring back what a newer read cleared. If a later request did commit first, the next Chats window settles the row.
    val newest = requestId > lastSuccessfulReadRequestId
    if (newest) lastSuccessfulReadRequestId = requestId
    val bound = if (newest) appState.attachedChatList.foldChatListRowFromMarkRead(accountRef, row) else null
    val rowLookup = bound?.lookupToAwait
    if (controllerCleared) return rowLookup
    if (newest) {
        if (row != null && bound == null) {
            val folded =
                latestChatListRow?.let { current ->
                    reduceSubscriptionChatListRow(current, row, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
                } ?: row
            applyAuthoritativeChatListRow(accountRef, folded)
        }
        successfulReadWithoutRow = if (row == null) latestChatListRow to trimmed else null
    }
    if (lastReadRequestId == requestId) {
        if (rowLookup == null) lastReadMessageId = confirmedReadMessageId
        lastSubmittedReadMessageId = trimmed
        if (consumeManualReminder) manualUnreadReminderConsumed = true
    }
    // A visit-level attention acknowledgement must not restart an
    // already-confirmed message's disappearing deadline after reopening.
    if (!readWasAlreadyConfirmed) {
        val anchoredAtSeconds = (clockMillis() / 1_000L).toULong()
        anchorReadExpiryUpTo(trimmed, anchoredAtSeconds)
    }
    return rowLookup
}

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
