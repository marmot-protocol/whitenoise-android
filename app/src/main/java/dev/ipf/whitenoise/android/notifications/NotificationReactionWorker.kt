package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.ensureNotificationActionRuntimeReady
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.sendNotificationReaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.UUID

internal enum class NotificationReactionSendOutcome {
    /** MDK published the reaction event. */
    Sent,

    /** MDK durably accepted the reaction and owns its later publication. */
    AcceptedPending,

    /** MDK froze the event but relay acknowledgement is unknown; it must not be sent again. */
    CompletionUnknown,

    /** The lock became active before MDK accepted the reaction. */
    BlockedByAppLock,
    RetryableFailure,
    NonRetryableFailure,
}

/** Maps MDK's accept disposition without claiming publication it did not report (#2928). */
internal fun notificationReactionOutcome(disposition: SendAcceptDispositionFfi): NotificationReactionSendOutcome =
    when (disposition) {
        SendAcceptDispositionFfi.PUBLISHED -> NotificationReactionSendOutcome.Sent
        SendAcceptDispositionFfi.ACCEPTED_PENDING -> NotificationReactionSendOutcome.AcceptedPending
        SendAcceptDispositionFfi.COMPLETION_UNKNOWN -> NotificationReactionSendOutcome.CompletionUnknown
    }

internal sealed interface NotificationReactionSendAttempt {
    data object Locked : NotificationReactionSendAttempt

    data class Completed(
        val outcome: NotificationReactionSendOutcome,
    ) : NotificationReactionSendAttempt
}

internal suspend fun attemptNotificationReactionSend(
    notificationActionsAllowed: () -> Boolean,
    sendReaction: suspend () -> NotificationReactionSendOutcome,
): NotificationReactionSendAttempt =
    if (notificationActionsAllowed()) {
        NotificationReactionSendAttempt.Completed(sendReaction())
    } else {
        NotificationReactionSendAttempt.Locked
    }

private sealed interface NotificationReactionInput {
    data class Ready(
        val action: NotificationAction,
        val reaction: String,
        val actionStartedAtMs: Long,
    ) : NotificationReactionInput

    data class CryptoFailure(
        val failure: Throwable,
    ) : NotificationReactionInput

    data object Malformed : NotificationReactionInput
}

class NotificationReactionWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? WhiteNoiseApplication ?: return Result.success()
        val retryStore = NotificationActionRetryStore.create(applicationContext, actionOwner)
        val retryKey = id.toString()
        return when (val input = decodeReactionInput(inputData)) {
            is NotificationReactionInput.Ready -> processReaction(application, input, retryStore, retryKey)
            is NotificationReactionInput.CryptoFailure ->
                notificationCryptoFailureResult(
                    input.failure,
                    retryStore,
                    retryKey,
                    TAG,
                    "notification_reaction_decrypt_failed",
                )
            NotificationReactionInput.Malformed -> terminalReactionResult(retryStore, retryKey, failureMessage = null)
        }
    }

    private suspend fun processReaction(
        application: WhiteNoiseApplication,
        input: NotificationReactionInput.Ready,
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        when {
            !notificationActionsAllowed(application) -> lockedReactionResult(retryStore, retryKey)
            retryStore.operationFailureCount(retryKey) >= NOTIFICATION_ACTION_MAX_ATTEMPTS ->
                terminalReactionResult(retryStore, retryKey, failureMessage = R.string.toast_reaction_failed)
            else -> sendReaction(application, input, retryStore, retryKey)
        }

    /** Gives an unlock instruction when the retry budget expires without App Lock authorization. */
    private suspend fun lockedReactionResult(
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        deferNotificationActionForLock(retryStore, retryKey) {
            terminalReactionResult(retryStore, retryKey, failureMessage = R.string.notification_action_unlock_required)
        }

    /** Sends once and completes MDK-accepted reactions without resending; failures follow the retry budget. */
    private suspend fun sendReaction(
        application: WhiteNoiseApplication,
        input: NotificationReactionInput.Ready,
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result {
        val started =
            runCatchingCancellable {
                withContext(Dispatchers.Main.immediate) { application.appState.ensureNotificationActionRuntimeReady() }
            }.isSuccess
        if (!started) {
            Log.w(TAG, "notification_reaction_runtime_start_failed")
            return retryableReactionFailureResult(retryStore, retryKey)
        }
        val sendAttempt =
            withContext(Dispatchers.Main.immediate) {
                attemptNotificationReactionSend(
                    notificationActionsAllowed = { application.appState.appLock.notificationActionsAllowed },
                    sendReaction = {
                        application.appState.sendNotificationReaction(
                            accountRef = input.action.target.accountRef,
                            groupIdHex = input.action.target.groupIdHex,
                            messageIdHex =
                                input.action.target.messageIdHex
                                    .orEmpty(),
                            reaction = input.reaction,
                        )
                    },
                )
            }
        return when (sendAttempt) {
            NotificationReactionSendAttempt.Locked -> lockedReactionResult(retryStore, retryKey)
            is NotificationReactionSendAttempt.Completed ->
                when (sendAttempt.outcome) {
                    NotificationReactionSendOutcome.Sent ->
                        completedReactionResult(application, input, retryStore, retryKey)
                    // MDK owns delivery of an accepted event; resending would duplicate it.
                    NotificationReactionSendOutcome.AcceptedPending,
                    NotificationReactionSendOutcome.CompletionUnknown,
                    -> {
                        Log.i(TAG, "notification_reaction_accepted outcome=${sendAttempt.outcome.name}")
                        completedReactionResult(application, input, retryStore, retryKey)
                    }
                    NotificationReactionSendOutcome.BlockedByAppLock -> lockedReactionResult(retryStore, retryKey)
                    NotificationReactionSendOutcome.RetryableFailure ->
                        retryableReactionFailureResult(retryStore, retryKey)
                    NotificationReactionSendOutcome.NonRetryableFailure ->
                        terminalReactionResult(retryStore, retryKey, failureMessage = R.string.toast_reaction_failed)
                }
        }
    }

    private suspend fun completedReactionResult(
        application: WhiteNoiseApplication,
        input: NotificationReactionInput.Ready,
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        withContext(NonCancellable) {
            runCatching {
                withContext(Dispatchers.Main.immediate) {
                    application.recentEmojiRecentsOwner.onEmojiUsed(input.reaction)
                }
            }.onFailure { Log.w(TAG, "notification_reaction_recent_emoji_failed") }
            runCatching {
                if (
                    !isStopped &&
                    !markReadAfterNotificationSend(
                        context = applicationContext,
                        appState = application.appState,
                        action = input.action,
                        allowRetryEnqueue = { !isStopped },
                    )
                ) {
                    Log.w(TAG, "notification_reaction_mark_read_failed")
                }
            }.onFailure { Log.w(TAG, "notification_reaction_mark_read_failed") }
            runCatching {
                // Receiver cleanup normally removes the card immediately. This
                // is a process-death fallback. It clears API 34+'s RemoteInput
                // lifetime extension generation-safely and deliberately reuses
                // the tap baseline so delayed work cannot clear newer siblings.
                dismissReactedNotification(
                    presenter = LocalNotificationPresenter(applicationContext),
                    action = input.action,
                    reaction = input.reaction,
                    dismissalBaselineMs = input.actionStartedAtMs,
                    restoreAttempts = 1,
                )
            }.onFailure { Log.w(TAG, "notification_reaction_card_cleanup_failed") }
            retryStore.clear(retryKey)
            Result.success()
        }

    private suspend fun retryableReactionFailureResult(
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        retryOrFinalizeNotificationAction(retryStore, retryKey) {
            terminalReactionResult(retryStore, retryKey, failureMessage = R.string.toast_reaction_failed)
        }

    /** Clears retry state, surfaces [failureMessage] on the main thread when present, and fails the work. */
    private suspend fun terminalReactionResult(
        retryStore: NotificationActionRetryStore,
        retryKey: String,
        @StringRes failureMessage: Int?,
    ): Result {
        retryStore.clear(retryKey)
        if (failureMessage != null) {
            withContext(NonCancellable) { showNotificationActionToast(applicationContext, failureMessage) }
        }
        return Result.failure()
    }

    private fun decodeReactionInput(data: Data): NotificationReactionInput {
        val action = NotificationActionWorkData.decode(data)?.takeIf { it.kind == NotificationActionKind.REACT }
        val encryptedReaction = reactionFromInput(data)
        if (action == null || encryptedReaction == null) return NotificationReactionInput.Malformed
        val actionStartedAtMs = reactionActionStartedAtMs(data) ?: System.currentTimeMillis()
        return runCatching { NotificationReplyCipher.create().decrypt(encryptedReaction, id, action) }.fold(
            onSuccess = { reaction ->
                normalizeNotificationReaction(reaction)
                    ?.let { NotificationReactionInput.Ready(action, it, actionStartedAtMs) }
                    ?: NotificationReactionInput.Malformed
            },
            onFailure = NotificationReactionInput::CryptoFailure,
        )
    }

    companion object {
        private const val TAG = "DMReactionWorker"
        private const val KEY_REACTION_IV = "reaction_iv"
        private const val KEY_REACTION_CIPHERTEXT = "reaction_ciphertext"
        private const val KEY_ACTION_STARTED_AT_MS = "action_started_at_ms"

        suspend fun enqueue(
            context: Context,
            action: NotificationAction,
            reaction: String,
            actionStartedAtMs: Long,
        ): Boolean {
            val id = UUID.randomUUID()
            return enqueue(context, action, reaction, actionStartedAtMs, id, NotificationReplyCipher::create)
        }

        internal suspend fun enqueue(
            context: Context,
            action: NotificationAction,
            reaction: String,
            actionStartedAtMs: Long,
            requestId: UUID,
            cipherFactory: () -> NotificationReplyCipher,
        ): Boolean =
            enqueueNotificationAction(TAG, "notification_reaction_enqueue_failed") {
                val normalizedReaction = requireNotNull(normalizeNotificationReaction(reaction))
                require(actionStartedAtMs > 0L)
                val encrypted = cipherFactory().encrypt(normalizedReaction, requestId, action)
                enqueueUniqueReactionWork(
                    workManager = WorkManager.getInstance(context.applicationContext),
                    workName = notificationReactionWorkName(action),
                    request = notificationReactionRequest(action, requestId, encrypted, actionStartedAtMs),
                )
            }

        internal suspend fun enqueueUniqueReactionWork(
            workManager: WorkManager,
            workName: String,
            request: OneTimeWorkRequest,
        ): Boolean {
            workManager.enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request).await()
            return workManager.getWorkInfosForUniqueWorkFlow(workName).first().any { it.id == request.id }
        }

        internal fun shouldRetryAfterFailure(operationAttempt: Int) = shouldRetryNotificationAction(operationAttempt)

        internal fun notificationReactionWorkName(action: NotificationAction): String {
            val digest = notificationActionTargetDigest(action)
            return "notification_reaction_$digest"
        }

        internal fun notificationReactionRequest(
            action: NotificationAction,
            requestId: UUID,
            encryptedReaction: EncryptedNotificationReply,
            actionStartedAtMs: Long,
        ) = notificationActionWorkRequest<NotificationReactionWorker>(
            action = action,
            input = reactionInputData(action, encryptedReaction, actionStartedAtMs),
            requestId = requestId,
        )

        internal fun reactionInputData(
            action: NotificationAction,
            encryptedReaction: EncryptedNotificationReply,
            actionStartedAtMs: Long,
        ): Data =
            NotificationActionWorkData.encodeEncrypted(
                action = action,
                ivKey = KEY_REACTION_IV,
                ciphertextKey = KEY_REACTION_CIPHERTEXT,
                encrypted = encryptedReaction,
            ) { putLong(KEY_ACTION_STARTED_AT_MS, actionStartedAtMs) }

        internal fun reactionFromInput(data: Data): EncryptedNotificationReply? =
            NotificationActionWorkData.decodeEncrypted(data, KEY_REACTION_IV, KEY_REACTION_CIPHERTEXT)

        internal fun reactionActionStartedAtMs(data: Data): Long? =
            data
                .getLong(KEY_ACTION_STARTED_AT_MS, Long.MIN_VALUE)
                .takeIf { it > 0L }
    }
}
