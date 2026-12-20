package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Streams live chat-list window and group-record updates until either stream or folder source changes. */
internal suspend fun ChatsController.streamLiveChatUpdates(
    accountRef: String,
    epoch: Long,
    completeChatList: Boolean,
    chatListStream: ChatListWindowSet,
    chatStream: ChatsSubscriptionHandle,
    connectionAttempt: ChatListConnectionState,
    onLiveUpdate: () -> Unit,
): Boolean =
    folderSource.receiveUntilChanged(completeChatList) {
        coroutineScope {
            // Bounded windows only, the complete stream already holds every folder chat.
            val folderJob =
                if (completeChatList) {
                    null
                } else {
                    launch { runFolderWindows(accountRef, chatListStream) }
                }
            try {
                runUntilFirstLiveSubscriptionEnds(
                    first = {
                        receiveLiveChatListWindows(accountRef, chatListStream, connectionAttempt, onLiveUpdate)
                    },
                    second = {
                        receiveLiveGroupUpdates(accountRef, epoch, chatStream, connectionAttempt, onLiveUpdate)
                    },
                )
            } finally {
                folderJob?.cancel()
            }
        }
    }

/** Streams local chat-list window updates into state without claiming network transport readiness. */
private suspend fun ChatsController.receiveLiveChatListWindows(
    accountRef: String,
    chatListStream: ChatListWindowSet,
    connectionAttempt: ChatListConnectionState,
    onLiveUpdate: () -> Unit,
) {
    chatListStream.receive { view, replacement ->
        appState.recoveryDiagnostics
            .recordChatListSubscriptionReceived()
            ?.let { generation ->
                pendingRecoveryProjectionGeneration.publish(generation)
            }
        chatsDebug {
            "chat list window view=$view sequence=${replacement.sequence} " +
                "rows=${replacement.rows.size} merged=${chatListStream.rows.size}"
        }
        requireCompleteChatListWindowRows(applyChatListWindowRows(accountRef, chatListStream))
        onLiveUpdate()
        appState.schedulePendingLocalGroupDeleteCleanup()
    }
    connectionOwner.noteSubscriptionBoundary(
        connectionAttempt,
        PerformancePhase.CONNECTION_CHAT_LIST_COMPLETED,
    )
}

private const val LOG_ACCOUNT_PREFIX_LENGTH = 8

internal fun requireSubscriptionAttached(
    attached: Boolean,
    message: String,
) {
    if (!attached) throw CancellationException(message)
}

/** Streams live group updates into state without claiming network transport readiness. */
private suspend fun ChatsController.receiveLiveGroupUpdates(
    accountRef: String,
    epoch: Long,
    chatStream: ChatsSubscriptionHandle,
    connectionAttempt: ChatListConnectionState,
    onLiveUpdate: () -> Unit,
) {
    var update = if (coroutineContextIsActive()) withContext(Dispatchers.IO) { chatStream.next() } else null
    while (update != null && isActiveBindEpoch(epoch) && coroutineContextIsActive()) {
        onLiveUpdate()
        if (presentationLifetime.isHostStarted && chatRowKey(update.groupIdHex) in chatRowsByGroup) {
            requestGroupProfiles(update)
        } else if (!presentationLifetime.isHostStarted) {
            pendingStoppedProfileRefresh = true
        }
        val prefix = accountRef.take(LOG_ACCOUNT_PREFIX_LENGTH)
        chatsDebug { "chat update account=$prefix ${update.debugSummary()}" }
        foldGroup(update)
        update = withContext(Dispatchers.IO) { chatStream.next() }
    }
    connectionOwner.noteSubscriptionBoundary(
        connectionAttempt,
        PerformancePhase.CONNECTION_CHATS_COMPLETED,
    )
}

private suspend fun coroutineContextIsActive(): Boolean = kotlin.coroutines.coroutineContext.isActive

/** Waits through the live-subscription retry backoff or an explicit retry signal and returns the next backoff. */
internal suspend fun ChatsController.awaitLiveSubscriptionRetryDelay(
    accountRef: String,
    currentRetryDelayMs: Long,
    receivedLiveUpdate: Boolean,
    lastFailureNotReady: Boolean,
): Long {
    var waitDelayMs =
        liveSubscriptionRetryDelayMillisAfterAttempt(
            currentRetryDelayMs = currentRetryDelayMs,
            receivedUpdate = receivedLiveUpdate,
        )
    if (lastFailureNotReady) waitDelayMs = minOf(waitDelayMs, NOT_READY_RETRY_DELAY_MS)
    val prefix = accountRef.take(LOG_ACCOUNT_PREFIX_LENGTH)
    chatsDebug { "chat subscriptions ended; retrying in ${waitDelayMs}ms account=$prefix" }
    connectionOwner.notePresentation(
        PerformancePhase.CONNECTION_RETRY_WAIT,
        durationMs = waitDelayMs,
    )
    val userRequestedRetry = withTimeoutOrNull(waitDelayMs) { retryLoadSignal.receive() } != null
    if (userRequestedRetry) {
        connectionOwner.notePresentation(PerformancePhase.CONNECTION_RETRY_REQUESTED)
    }
    return if (userRequestedRetry) {
        LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS
    } else {
        nextLiveSubscriptionRetryDelayMillis(waitDelayMs)
    }
}

/** Records a live chat-list subscription failure, updates UI error state, and reports whether it was not-ready. */
internal fun ChatsController.recordLiveChatSubscriptionFailure(
    accountRef: String,
    connectionAttempt: ChatListConnectionState,
    throwable: Throwable,
): Boolean {
    connectionOwner.noteSubscriptionBoundary(
        connectionAttempt,
        PerformancePhase.CONNECTION_SUBSCRIPTION_FAILED,
    )
    val prefix = accountRef.take(LOG_ACCOUNT_PREFIX_LENGTH)
    chatsDebug(throwable) {
        "live chat subscription failed account=$prefix: ${throwable.message ?: throwable.javaClass.simpleName}"
    }
    isLoading = false
    val hasLoadedContent = chatRows.isNotEmpty()
    val notReady = DiagnosticFormatter.isNotReady(throwable)
    error =
        privacySafeErrorPresentation(
            operationCode = if (hasLoadedContent) "CHAT_LIST_REFRESH" else "CHAT_LIST_LOAD",
            throwable = throwable,
            message = AppText.Resource(chatListSubscriptionErrorRes(notReady, hasLoadedContent)),
        )
    return notReady
}
