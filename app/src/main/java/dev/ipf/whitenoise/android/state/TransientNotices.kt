package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationTriggerFfi.NEW_MESSAGE
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class NoticeOwner(
    val accountRef: String?,
    val runtime: Int,
)

/** Holds the latest confirmation or status separately from the partial outcome the user can dismiss. */
internal class TransientNotices(
    private val currentOwner: () -> NoticeOwner,
) {
    var transient by mutableStateOf<TransientNotice?>(null)
        private set

    private var retained by mutableStateOf<RetainedPartialNotice?>(null)

    // staleness-exempt: monotonically unique notice identity, not an async publication fence.
    private var transientNoticeSequence = 0L

    fun partial(): TransientNotice? = retained?.takeIf { it.owner == currentOwner() }?.notice

    fun publish(
        title: AppText,
        detail: AppText?,
        kind: TransientNoticeKind,
        conversation: ConversationNoticeDestination? = null,
    ): TransientNotice {
        val notice = TransientNotice(++transientNoticeSequence, title, detail, conversation, kind)
        if (kind == TransientNoticeKind.Partial) {
            retained = RetainedPartialNotice(currentOwner(), notice)
        } else {
            transient = notice
        }
        return notice
    }

    fun dismiss(notice: TransientNotice?) {
        if (transient === notice) transient = null
        if (retained?.notice === notice) retained = null
    }
}

private data class RetainedPartialNotice(
    val owner: NoticeOwner,
    val notice: TransientNotice,
)

/**
 * Tells the user about an [event] that needs saying wherever they are in the app. Each notice is presented on the
 * main thread as a child of [scope], so none delays the next event; [marmot] clears MDK's record of one once shown.
 * A group-change notice runs in [streamScope] instead, so the end of the stream that reported it withdraws it unseen.
 */
internal fun WhiteNoiseAppState.presentEventNotices(
    event: MarmotEventFfi,
    marmot: MarmotInterface,
    scope: CoroutineScope,
    streamScope: CoroutineScope,
) {
    retentionWakes.onEvent(event)
    if (event is MarmotEventFfi.PeerPqKeyAlertsChanged) peerKeyChanges.invalidate()
    // MDK retries no group change it could not make, so the user is told, and its record is cleared once seen.
    groupChangeNotice(event)?.let { notice ->
        streamScope.launch(Dispatchers.Main) {
            if (showGroupChangeNotice(notice)) {
                withContext(Dispatchers.IO) { runCatchingCancellable { marmot.acknowledgeGroupChange(notice) } }
            }
        }
    }
    // A chat MDK could not return to its latest state needs a full restart to retry.
    rewindRestoreFailure(event)?.let { failure ->
        scope.launch(Dispatchers.Main) { presentRewindRestoreFailure(failure) }
    }
    // Another of the account's devices removed this one: MDK has signed the account out here.
    deviceUnlinkedAccount(event)?.let { account ->
        // Captured before the handler is queued, so a removal that reaches the main thread first still outdates it.
        val copy = accountSession.copyLifetimes.capture(account)
        // The privacy cleanup belongs to the mutation scope from here, so cancelling this listener before its queued
        // notice runs cannot leave the account's cards and shortcuts behind. Only the notice stays on [scope].
        val cleanup = startUnlinkedAccountCleanup(account, copy, Dispatchers.Main)
        scope.launch(Dispatchers.Main) { presentDeviceUnlinked(account, copy, cleanup) }
    }
    // MDK found a sign-in or changed the security warning: the banner, badge and notifications follow it.
    signInAlertAccount(event)?.let { account -> scope.launch { refreshSignInAlerts(account) } }
    if (event is MarmotEventFfi.DeviceLinkChanged) {
        scope.launch(Dispatchers.Main) { refreshMissedDeviceLinkAttempts(event.accountLabel) }
    }
}

/** A new-message receipt can carry media from a peer or another device signed in to this account. */
internal fun needsIncomingAttachmentDownload(update: NotificationUpdateFfi) = update.trigger == NEW_MESSAGE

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
        connectionOwner.noteLiveUpdate(connectionAttempt)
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
        connectionOwner.noteLiveUpdate(connectionAttempt)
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
