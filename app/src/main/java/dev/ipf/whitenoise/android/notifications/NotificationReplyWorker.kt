package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ensureNotificationActionRuntimeReady
import dev.ipf.whitenoise.android.state.isLocalSendKnownUnsent
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.saveUnsentNotificationReply
import dev.ipf.whitenoise.android.state.sendNotificationReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private const val TAG = "DMReplyWorker"

internal sealed interface NotificationReplyInput {
    data class Encrypted(
        val reply: EncryptedNotificationReply,
    ) : NotificationReplyInput

    data class LegacyPlaintext(
        val reply: String,
    ) : NotificationReplyInput

    data object Malformed : NotificationReplyInput
}

/** The decoded action and reply plus the completion and retry state shared by every step of one reply attempt. */
private class ReplyAttemptContext(
    val action: NotificationAction,
    val reply: String,
    val containsLegacyPlaintext: Boolean,
    val completionStore: NotificationReplyCompletionStore,
    val completionKey: String,
    val retryStore: NotificationActionRetryStore,
    val retryKey: String,
    val draftOnly: Boolean,
) {
    /** What a replayed attempt says when the text is not in the draft: how to send it, if App Lock had refused it. */
    @get:StringRes
    val unsavedNotice: Int
        get() = if (draftOnly) R.string.notification_action_unlock_required else R.string.toast_send_failed
}

/** No attempt reached MDK, or MDK itself says that it does not hold the reply. */
private suspend fun ReplyAttemptContext.isKnownUnsent(context: Context): Boolean =
    when (val recovery = completionStore.recoveryLookup(completionKey)) {
        NotificationReplyRecoveryLookup.NotStarted -> true
        is NotificationReplyRecoveryLookup.TokenAttempt ->
            withContext(Dispatchers.Main.immediate) {
                (context as WhiteNoiseApplication)
                    .appState
                    .isLocalSendKnownUnsent(action.target.accountRef, action.target.groupIdHex, recovery.clientToken)
            }
        // Attempts from before client tokens cannot be looked up.
        NotificationReplyRecoveryLookup.Indeterminate, is NotificationReplyRecoveryLookup.Ready -> false
    }

/** Why the unsent reply must not become a draft, or null when it can. Replies queued by older builds may be either. */
@StringRes
private fun ReplyAttemptContext.draftRefusal(): Int? =
    when {
        OutgoingSecretDetector.detect(reply) != null -> R.string.notification_reply_secret_blocked
        exceedsOutgoingMessageLimit(reply) -> R.string.toast_message_too_long
        else -> null
    }

/** Puts an unsent [reply] in its chat's draft, once per process for one [requestKey]. Returns whether it is there. */
internal suspend fun saveUnsentReplyAsDraft(
    context: Context,
    target: NotificationTarget,
    requestKey: String,
    reply: String,
): Boolean {
    val application = context as? WhiteNoiseApplication ?: return false
    return runCatchingCancellable {
        application.appState.saveUnsentNotificationReply(target, requestKey, reply)
    }.onFailure { Log.w(TAG, "notification_reply_draft_save_failed") }
        .getOrDefault(false)
}

class NotificationReplyWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? WhiteNoiseApplication ?: return Result.success()
        val retryStore = NotificationActionRetryStore.create(applicationContext, actionOwner)
        val retryKey = id.toString()
        val action =
            notificationReplyActionFromInput(inputData)
                ?: return Result.failure().also { retryStore.clear(retryKey) }
        val replyInput = notificationReplyFromInput(inputData)
        // Legacy rows exist after an upgrade: process once, never retain plaintext for backoff.
        val containsLegacyPlaintext = replyInput is NotificationReplyInput.LegacyPlaintext
        val reply =
            when (replyInput) {
                is NotificationReplyInput.LegacyPlaintext -> replyInput.reply.trim()
                is NotificationReplyInput.Encrypted ->
                    runCatchingCancellable {
                        NotificationReplyCipher.create().decrypt(replyInput.reply, id, action).trim()
                    }.getOrElse { failure ->
                        return notificationCryptoFailureResult(
                            failure,
                            retryStore,
                            retryKey,
                            TAG,
                            "notification_reply_decrypt_failed",
                        )
                    }
                NotificationReplyInput.Malformed -> return Result.failure().also { retryStore.clear(retryKey) }
            }
        if (reply.isBlank()) return Result.success().also { retryStore.clear(retryKey) }
        val completionStore = NotificationReplyCompletionStore.create(applicationContext, actionOwner)
        // WorkManager keeps this id stable across retries and assigns a new one
        // to every separately enqueued reply, even when the text is identical.
        val completionKey = notificationReplyCompletionKey(id)
        val attempt =
            ReplyAttemptContext(
                action,
                reply,
                containsLegacyPlaintext,
                completionStore,
                completionKey,
                retryStore,
                retryKey,
                draftOnly = inputData.getBoolean(KEY_DRAFT_ONLY, false),
            )
        val committedMessageId = completionStore.committedMessageId(completionKey)
        val accepted = committedMessageId?.let(ConversationController.HEX_MESSAGE_ID::matches) == true
        if (completionStore.isCompleted(completionKey) || accepted) {
            if (accepted) withContext(Dispatchers.IO) { completionStore.markCompleted(completionKey) }
            return completedReplyResult(
                application = application,
                action = action,
                reply = reply,
                ensureRuntimeReady = true,
            ).also { retryStore.clear(retryKey) }
        }
        when (completionStore.abandonedOutcome(completionKey)) {
            NotificationReplyAbandonedOutcome.Success -> return Result.success().also { retryStore.clear(retryKey) }
            // Crash recovery: the abandon marker persisted but the process died before the failure was surfaced.
            NotificationReplyAbandonedOutcome.Failure -> return abandonedReplyResult(attempt, keepDraft = false)
            NotificationReplyAbandonedOutcome.DraftPending -> return abandonedReplyResult(attempt, keepDraft = true)
            null -> Unit
        }
        if (attempt.draftOnly) return refusedReplyResult(attempt)
        return executeReplyAttempt(application, attempt, reply)
    }

    /**
     * Ends a reply already recorded as abandoned, so nothing here can send it any more. Puts the text in the chat's
     * draft if [keepDraft], retrying a failed save within the attempt budget, then restores the card. The card says
     * where the text is, or shows [notice] when it was not saved.
     */
    private suspend fun abandonedReplyResult(
        attempt: ReplyAttemptContext,
        keepDraft: Boolean,
        @StringRes notice: Int = attempt.unsavedNotice,
    ): Result {
        val saved =
            keepDraft &&
                saveUnsentReplyAsDraft(applicationContext, attempt.action.target, attempt.completionKey, attempt.reply)
        val end: suspend () -> Result = {
            attempt.retryStore.clear(attempt.retryKey)
            surfaceNotificationReplyFailure(
                applicationContext,
                attempt.action,
                if (saved) R.string.notification_reply_saved_as_draft else notice,
            )
            Result.failure()
        }
        return if (keepDraft && !saved) {
            retryOrFinalizeNotificationAction(
                attempt.retryStore,
                attempt.retryKey,
                attempt.containsLegacyPlaintext,
                end,
            )
        } else {
            end()
        }
    }

    /** Ends a reply that App Lock refused: it goes to the chat's draft and is never sent from here (#5977). */
    private suspend fun refusedReplyResult(attempt: ReplyAttemptContext): Result =
        finalizeReplyFailure(
            attempt = attempt,
            failureReason = "app lock refused the reply",
            notice = R.string.notification_action_unlock_required,
        )

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    /** Runs one send attempt for an already decoded reply, honoring App Lock, the attempt budget, and recovery. */
    private suspend fun executeReplyAttempt(
        application: WhiteNoiseApplication,
        attempt: ReplyAttemptContext,
        reply: String,
    ): Result {
        val action = attempt.action
        val containsLegacyPlaintext = attempt.containsLegacyPlaintext
        val actionsAllowed = notificationActionsAllowed(application)
        if (!actionsAllowed && !attempt.completionStore.hasStarted(attempt.completionKey)) {
            return lockedReplyResult(action, containsLegacyPlaintext, attempt)
        }
        val sendBudgetAvailable =
            attempt.retryStore.operationFailureCount(attempt.retryKey) < NOTIFICATION_ACTION_MAX_ATTEMPTS
        if (actionsAllowed && !sendBudgetAvailable && !attempt.completionStore.hasStarted(attempt.completionKey)) {
            return finalizeReplyFailure(attempt)
        }

        var lockedDuringRecovery = !actionsAllowed
        return try {
            withContext(Dispatchers.Main.immediate) { application.appState.ensureNotificationActionRuntimeReady() }
            val sendOutcome =
                withContext(Dispatchers.Main.immediate) {
                    application.appState.sendNotificationReply(
                        accountRef = action.target.accountRef,
                        groupIdHex = action.target.groupIdHex,
                        afterMessageIdHex = action.target.messageIdHex.orEmpty(),
                        text = reply,
                        completionStore = attempt.completionStore,
                        completionKey = attempt.completionKey,
                        refusalAfterRecovery = {
                            lockedDuringRecovery = !application.appState.appLock.notificationActionsAllowed
                            when {
                                lockedDuringRecovery -> NotificationReplySendOutcome.BlockedByAppLock
                                !sendBudgetAvailable -> NotificationReplySendOutcome.NonRetryableFailure
                                else -> null
                            }
                        },
                    )
                }
            if (lockedDuringRecovery && sendOutcome.isRetryable) {
                return lockedReplyResult(action, containsLegacyPlaintext, attempt, priorAcceptanceUnknown = true)
            }
            handleSendOutcome(application, attempt, reply, sendOutcome)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (throwable: Throwable) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "reply worker failed group=${action.target.groupIdHex.take(8)}", throwable)
            }
            if (lockedDuringRecovery) {
                lockedReplyResult(action, containsLegacyPlaintext, attempt, priorAcceptanceUnknown = true)
            } else {
                replyFailureResult(attempt)
            }
        }
    }

    /** Maps a finished send outcome to the worker result, clearing or retaining retry state as needed. */
    private suspend fun handleSendOutcome(
        application: WhiteNoiseApplication,
        attempt: ReplyAttemptContext,
        reply: String,
        sendOutcome: NotificationReplySendOutcome,
    ): Result =
        when (sendOutcome) {
            NotificationReplySendOutcome.Sent,
            NotificationReplySendOutcome.AcceptedPending,
            NotificationReplySendOutcome.AlreadyCommitted,
            -> {
                withContext(Dispatchers.IO) { attempt.completionStore.markCompleted(attempt.completionKey) }
                completedReplyResult(application, attempt.action, reply).also {
                    attempt.retryStore.clear(attempt.retryKey)
                }
            }
            NotificationReplySendOutcome.BlockedByAppLock ->
                lockedReplyResult(attempt.action, attempt.containsLegacyPlaintext, attempt)
            NotificationReplySendOutcome.RetryableFailure,
            NotificationReplySendOutcome.DeliveryNotConfirmed,
            NotificationReplySendOutcome.NonRetryableFailure,
            NotificationReplySendOutcome.TooLong,
            NotificationReplySendOutcome.ContainsSecret,
            -> {
                notificationReplyActionHandled(sent = false)
                replySendFailureResult(attempt, sendOutcome)
            }
        }

    /**
     * Dismisses the replied notification card concurrently with advancing the native read cursor
     * so the shade spinner clears as soon as the reply is durably sent. When [ensureRuntimeReady]
     * is true (crash-recovery replays that skipped [executeReplyAttempt]), ensures the action
     * runtime is started before marking the source message read.
     */
    private suspend fun completedReplyResult(
        application: WhiteNoiseApplication,
        action: NotificationAction,
        reply: String,
        ensureRuntimeReady: Boolean = false,
    ): Result {
        // Capture before post-send mark-read and retry scheduling so a newer sibling card
        // arriving during those round-trips is not dismissed by reply cleanup.
        val dismissBaselineMs = NotificationReplyDismissTiming.nowMillis()
        coroutineScope {
            launch {
                runCatchingCancellable {
                    dismissSentReplyNotification(applicationContext, action, reply, dismissBaselineMs)
                }.onFailure { Log.w(TAG, "notification_reply_card_cleanup_failed") }
            }
            launch {
                runCatchingCancellable {
                    if (ensureRuntimeReady) {
                        runCatchingCancellable {
                            withContext(Dispatchers.Main.immediate) {
                                application.appState.ensureNotificationActionRuntimeReady()
                            }
                        }.onFailure { Log.w(TAG, "notification_reply_mark_read_runtime_start_failed") }
                    }
                    if (
                        !markReadAfterNotificationSend(
                            context = applicationContext,
                            appState = application.appState,
                            action = action,
                            allowRetryEnqueue = { !isStopped },
                        )
                    ) {
                        notificationWarning(TAG, "reply sent but mark-read failed") {
                            val target = action.target
                            val messageId = target.messageIdHex.orEmpty()
                            "group=${target.groupIdHex.take(8)} message=${messageId.take(8)}"
                        }
                    }
                }.onFailure { Log.w(TAG, "notification_reply_mark_read_cleanup_failed") }
            }
        }
        notificationReplyActionHandled(sent = true)
        return Result.success()
    }

    /** Retries a thrown send failure within budget, and otherwise finalizes the reply as failed. */
    private suspend fun replyFailureResult(attempt: ReplyAttemptContext): Result =
        retryOrFinalizeNotificationAction(attempt.retryStore, attempt.retryKey, attempt.containsLegacyPlaintext) {
            finalizeReplyFailure(attempt)
        }

    /** Retries a retryable send within its budget, and otherwise ends the reply with a matching notice. */
    @Suppress("ReturnCount")
    private suspend fun replySendFailureResult(
        attempt: ReplyAttemptContext,
        outcome: NotificationReplySendOutcome,
    ): Result {
        val operationAttempt =
            if (outcome.isRetryable) {
                attempt.retryStore.recordOperationFailureAttempt(attempt.retryKey)
            } else {
                null
            }
        val result = resultAfterSendOutcome(outcome, operationAttempt, attempt.containsLegacyPlaintext)
        if (result == Result.retry()) return result
        if (outcome == NotificationReplySendOutcome.DeliveryNotConfirmed) {
            attempt.retryStore.clear(attempt.retryKey)
            surfaceNotificationReplyFailure(applicationContext, attempt.action, R.string.delivery_not_confirmed)
            return Result.failure()
        }
        val reason =
            when (outcome) {
                NotificationReplySendOutcome.NonRetryableFailure -> "non-retryable send failure"
                NotificationReplySendOutcome.TooLong -> "over-limit reply"
                NotificationReplySendOutcome.ContainsSecret -> "secret key reply"
                else -> null
            }
        val notice =
            when (outcome) {
                NotificationReplySendOutcome.TooLong -> R.string.toast_message_too_long
                NotificationReplySendOutcome.ContainsSecret -> R.string.notification_reply_secret_blocked
                else -> R.string.toast_send_failed
            }
        return finalizeReplyFailure(attempt, failureReason = reason, notice = notice)
    }

    /** Defers encrypted work while locked and retires a terminal receipt only after resolving prior acceptance. */
    private suspend fun lockedReplyResult(
        action: NotificationAction,
        containsLegacyPlaintext: Boolean,
        attempt: ReplyAttemptContext,
        priorAcceptanceUnknown: Boolean = false,
    ): Result =
        deferNotificationActionForLock(attempt.retryStore, attempt.retryKey, containsLegacyPlaintext) {
            if (priorAcceptanceUnknown) {
                attempt.retryStore.clear(attempt.retryKey)
                surfaceNotificationReplyFailure(applicationContext, action, R.string.delivery_not_confirmed)
                Result.failure()
            } else {
                finalizeReplyFailure(
                    attempt = attempt,
                    failureReason = "app lock prevented send",
                    notice = R.string.notification_action_unlock_required,
                )
            }
        }

    /**
     * Gives up on sending: records the reply as abandoned, then keeps it as a draft and restores the card. A reply
     * that may have been sent is not offered again, so its text is kept only when it is known to be unsent. Text that
     * may not be a draft gets the notice for that instead.
     */
    private suspend fun finalizeReplyFailure(
        attempt: ReplyAttemptContext,
        failureReason: String? = null,
        @StringRes notice: Int = R.string.toast_send_failed,
    ): Result {
        // Asked first, because recording the reply as abandoned forgets its token.
        val knownUnsent = attempt.isKnownUnsent(applicationContext)
        val refusal = if (knownUnsent) attempt.draftRefusal() else null
        val keepDraft = knownUnsent && refusal == null
        // Only persist the abandon marker once we're actually giving up (off the
        // worker thread); if it can't be recorded, retry encrypted work to preserve crash recovery.
        val outcome =
            if (keepDraft) {
                NotificationReplyAbandonedOutcome.DraftPending
            } else {
                NotificationReplyAbandonedOutcome.Failure
            }
        val persisted =
            withContext(Dispatchers.IO) { attempt.completionStore.markAbandoned(attempt.completionKey, outcome) }
        if (!persisted && !attempt.containsLegacyPlaintext) return Result.retry()
        val reason =
            failureReason ?: if (attempt.containsLegacyPlaintext) {
                "legacy plaintext cannot be retained"
            } else {
                "retry limit reached"
            }
        val count = attempt.retryStore.operationFailureCount(attempt.retryKey)
        notificationWarning(TAG, "reply failed ($reason) attempts=$count") {
            "group=${attempt.action.target.groupIdHex.take(8)}"
        }
        // Sending is over, so saving the draft starts with a full budget.
        attempt.retryStore.clear(attempt.retryKey)
        return abandonedReplyResult(attempt, keepDraft, refusal ?: notice)
    }

    /** Clears Android's direct-reply lifetime extension via same-generation re-post, then cancels matching cards. */
    private suspend fun dismissSentReplyNotification(
        appContext: Context,
        action: NotificationAction,
        reply: String,
        dismissBaselineMs: Long,
    ) {
        val presenter = LocalNotificationPresenter(appContext)
        withContext(NonCancellable) {
            try {
                val resolved =
                    retryReplyCardRestore {
                        presenter.markDirectReplyHandled(
                            notificationTag = action.notificationTag,
                            notificationId = action.notificationId,
                            replyText = reply,
                            repliedMessageIdHex = action.target.messageIdHex,
                        )
                    }
                // The worker always waited once more after its final miss before the sibling sweep below.
                delay(
                    if (resolved) {
                        NotificationReplyDismissTiming.settleMillis
                    } else {
                        NotificationReplyDismissTiming.retryDelayMillis
                    },
                )
            } finally {
                // The replied card was deliberately re-posted above to clear the
                // direct-reply lifetime extension. Cancel it only when its stamped
                // latest-message id still matches the replied action target.
                presenter.cancelRepliedConversationCardIfSameGeneration(
                    notificationTag = action.notificationTag,
                    notificationId = action.notificationId,
                    repliedMessageIdHex = action.target.messageIdHex,
                )
                presenter.dismissConversationSiblingCardsNotNewerThan(
                    accountRef = action.target.accountRef,
                    groupIdHex = action.target.groupIdHex,
                    sinceMs = dismissBaselineMs,
                )
            }
        }
    }

    companion object {
        private const val KEY_LEGACY_REPLY = "reply"
        private const val KEY_REPLY_IV = "reply_iv"
        private const val KEY_REPLY_CIPHERTEXT = "reply_ciphertext"
        private const val KEY_DRAFT_ONLY = "reply_draft_only"
        private const val COMPLETION_KEY_PREFIX = "notification_reply_"

        /** Queues [reply], sealed for this request, to be sent, or only saved to the chat's draft if [draftOnly]. */
        suspend fun enqueue(
            context: Context,
            action: NotificationAction,
            reply: String,
            draftOnly: Boolean = false,
        ): Boolean =
            enqueueNotificationAction(TAG, "notification_reply_enqueue_failed") {
                val requestId = UUID.randomUUID()
                val encryptedReply = NotificationReplyCipher.create().encrypt(reply, requestId, action)
                WorkManager
                    .getInstance(context.applicationContext)
                    .enqueue(notificationReplyRequest(action, requestId, encryptedReply, draftOnly))
                    .await()
                true
            }

        internal fun shouldRetryAfterFailure(
            runAttemptCount: Int,
            containsLegacyPlaintext: Boolean = false,
        ): Boolean = shouldRetryNotificationAction(runAttemptCount, containsLegacyPlaintext)

        internal fun shouldRetryAfterSendOutcome(
            outcome: NotificationReplySendOutcome,
            operationFailureAttempt: Int,
            containsLegacyPlaintext: Boolean = false,
        ): Boolean =
            outcome.isRetryable &&
                shouldRetryAfterFailure(operationFailureAttempt, containsLegacyPlaintext)

        internal fun resultAfterSendOutcome(
            outcome: NotificationReplySendOutcome,
            operationFailureAttempt: Int?,
            containsLegacyPlaintext: Boolean = false,
        ): Result =
            when {
                outcome == NotificationReplySendOutcome.Sent ||
                    outcome == NotificationReplySendOutcome.AcceptedPending ||
                    outcome == NotificationReplySendOutcome.AlreadyCommitted -> Result.success()
                // A retryable failure whose attempt count couldn't be persisted (null)
                // fails closed: retrying without a durable count lets the bound never
                // advance and WorkManager loop unbounded, matching the fail-closed guards
                // in retryOrFinalizeNotificationAction / notificationCryptoFailureResult.
                operationFailureAttempt != null &&
                    shouldRetryAfterSendOutcome(outcome, operationFailureAttempt, containsLegacyPlaintext) ->
                    Result.retry()
                else -> Result.failure()
            }

        internal fun shouldRetryAfterCryptoFailure(
            failure: Throwable,
            operationFailureAttempt: Int,
        ): Boolean = shouldRetryNotificationCryptoFailure(failure, operationFailureAttempt)

        /** The work for one reply. Saving a draft is local, so [draftOnly] work does not wait for a network. */
        internal fun notificationReplyRequest(
            action: NotificationAction,
            requestId: UUID,
            encryptedReply: EncryptedNotificationReply,
            draftOnly: Boolean = false,
        ) = notificationActionWorkRequest<NotificationReplyWorker>(
            action = action,
            input = notificationReplyInputData(action, encryptedReply, draftOnly),
            requestId = requestId,
            requireNetwork = !draftOnly,
        )

        /** Encodes one sealed reply, marking work that may only save it as a draft. */
        internal fun notificationReplyInputData(
            action: NotificationAction,
            encryptedReply: EncryptedNotificationReply,
            draftOnly: Boolean = false,
        ): Data =
            NotificationActionWorkData.encodeEncrypted(action, KEY_REPLY_IV, KEY_REPLY_CIPHERTEXT, encryptedReply) {
                if (draftOnly) putBoolean(KEY_DRAFT_ONLY, true)
            }

        internal fun notificationReplyFromInput(data: Data): NotificationReplyInput {
            val encrypted = NotificationActionWorkData.decodeEncrypted(data, KEY_REPLY_IV, KEY_REPLY_CIPHERTEXT)
            val hasIv = data.getByteArray(KEY_REPLY_IV) != null
            val hasCiphertext = data.getByteArray(KEY_REPLY_CIPHERTEXT) != null
            val legacyReply = data.getString(KEY_LEGACY_REPLY)
            return when {
                encrypted != null && legacyReply == null -> NotificationReplyInput.Encrypted(encrypted)
                !hasIv && !hasCiphertext && legacyReply != null -> NotificationReplyInput.LegacyPlaintext(legacyReply)
                else -> NotificationReplyInput.Malformed
            }
        }

        internal fun notificationReplyActionFromInput(data: Data) = NotificationActionWorkData.decode(data)

        internal fun notificationReplyCompletionKey(workRequestId: UUID): String = COMPLETION_KEY_PREFIX + workRequestId
    }
}
