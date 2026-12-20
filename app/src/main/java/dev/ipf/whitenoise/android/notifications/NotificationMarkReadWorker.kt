package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.ensureNotificationActionRuntimeReady
import dev.ipf.whitenoise.android.state.isNotificationMarkReadRetrySuppressed
import dev.ipf.whitenoise.android.state.markNotificationMessageReadIfAllowed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result of attempting to advance the native read cursor for a notification action.
 *
 * Callers that defer follow-up work after an accepted reply or reaction treat both
 * [RetryableOrLocked.Locked] and [RetryableOrLocked.RetryableFailure] as [RetryableOrLocked]
 * so transient errors enqueue a durable retry, while [NotificationMarkReadWorker] keeps App Lock
 * deferral separate from the bounded operation-failure attempt cap.
 */
internal sealed interface NotificationMarkReadOutcome {
    /** Native read cursor was updated (or was already at or past the target message). */
    data object Marked : NotificationMarkReadOutcome

    /**
     * Target identifiers were valid, but native admission was denied by App Lock or failed
     * transiently and should be retried.
     */
    sealed interface RetryableOrLocked : NotificationMarkReadOutcome {
        /** App Lock denied native admission; workers defer on the independent lock-wait budget. */
        data object Locked : RetryableOrLocked

        /** Runtime or native/storage call failed transiently; workers retry on the attempt budget. */
        data object RetryableFailure : RetryableOrLocked
    }

    /** Account, group, or message identifier is malformed and cannot succeed on retry. */
    data object Invalid : NotificationMarkReadOutcome
}

class NotificationMarkReadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? WhiteNoiseApplication ?: return Result.success()
        val retryStore = NotificationActionRetryStore.create(applicationContext, actionOwner)
        val retryKey = id.toString()
        val action =
            NotificationActionWorkData
                .decode(inputData)
                ?.takeIf {
                    it.kind == NotificationActionKind.MARK_READ &&
                        ConversationController.HEX_MESSAGE_ID.matches(it.target.messageIdHex.orEmpty())
                }
                ?: return Result.failure().also { retryStore.clear(retryKey) }
        if (!notificationActionsAllowed(application)) return lockedMarkReadResult(retryStore, retryKey)
        if (retryStore.operationFailureCount(retryKey) >= NOTIFICATION_ACTION_MAX_ATTEMPTS) {
            return Result.failure().also { retryStore.clear(retryKey) }
        }
        return try {
            // Reuse the tap timestamp when supplied (so delayed fallback cleanup cannot dismiss
            // newer siblings), or capture before the round-trip for older queued work.
            val dismissBaselineMs = markReadActionStartedAtMs(inputData) ?: System.currentTimeMillis()
            val outcome =
                withContext(Dispatchers.Main.immediate) {
                    application.appState.ensureNotificationActionRuntimeReady()
                    if (!application.appState.appLock.notificationActionsAllowed) {
                        return@withContext NotificationMarkReadOutcome.RetryableOrLocked.Locked
                    }
                    application.appState.markNotificationMessageReadIfAllowed(
                        accountRef = action.target.accountRef,
                        groupIdHex = action.target.groupIdHex,
                        messageIdHex = action.target.messageIdHex.orEmpty(),
                    )
                }
            settleMarkReadOutcome(outcome, action, dismissBaselineMs, retryStore, retryKey)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (throwable: Throwable) {
            notificationWarning(TAG, "mark-read worker failed", throwable) {
                "group=${action.target.groupIdHex.take(8)}"
            }
            markReadFailureResult(retryStore, retryKey)
        }
    }

    /** Translates a typed mark-read [outcome] into card dismissal, lock deferral, retry, or terminal failure. */
    private suspend fun settleMarkReadOutcome(
        outcome: NotificationMarkReadOutcome,
        action: NotificationAction,
        dismissBaselineMs: Long,
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        when (outcome) {
            NotificationMarkReadOutcome.Marked -> {
                if (inputData.getBoolean(DISMISS_CARD_KEY, true)) {
                    LocalNotificationPresenter(applicationContext).dismissActionNotificationAndOlderSiblings(
                        notificationTag = action.notificationTag,
                        notificationId = action.notificationId,
                        actedMessageIdHex = action.target.messageIdHex,
                        accountRef = action.target.accountRef,
                        groupIdHex = action.target.groupIdHex,
                        sinceMs = dismissBaselineMs,
                    )
                }
                Result.success().also { retryStore.clear(retryKey) }
            }
            NotificationMarkReadOutcome.RetryableOrLocked.Locked -> lockedMarkReadResult(retryStore, retryKey)
            NotificationMarkReadOutcome.RetryableOrLocked.RetryableFailure ->
                markReadFailureResult(retryStore, retryKey)
            NotificationMarkReadOutcome.Invalid -> Result.failure().also { retryStore.clear(retryKey) }
        }

    /** Uses the independent lock-wait budget when the action cannot reach the runtime. */
    private suspend fun lockedMarkReadResult(
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        deferNotificationActionForLock(retryStore, retryKey) {
            Result.failure().also { retryStore.clear(retryKey) }
        }

    /** Retries a failed mark-read within the attempt budget, then clears retry state and fails. */
    private suspend fun markReadFailureResult(
        retryStore: NotificationActionRetryStore,
        retryKey: String,
    ): Result =
        retryOrFinalizeNotificationAction(retryStore, retryKey) {
            Result.failure().also { retryStore.clear(retryKey) }
        }

    companion object {
        private const val TAG = "DMMarkReadWorker"
        private const val DISMISS_CARD_KEY = "dismiss_card"
        private const val KEY_ACTION_STARTED_AT_MS = "action_started_at_ms"

        /** Keeps repeated actions durable, with a distinct key for a cursor-only update after sending. */
        suspend fun enqueue(
            context: Context,
            action: NotificationAction,
            dismissCard: Boolean = true,
            actionStartedAtMs: Long = 0L,
        ): Boolean =
            enqueueNotificationAction(TAG, "notification_mark_read_enqueue_failed") {
                WorkManager
                    .getInstance(context.applicationContext)
                    .enqueueUniqueWork(
                        notificationMarkReadWorkName(action, dismissCard),
                        ExistingWorkPolicy.KEEP,
                        notificationMarkReadRequest(action, dismissCard, actionStartedAtMs),
                    ).await()
                true
            }

        /** Whether another attempt remains after [runAttemptCount] failed runs. */
        internal fun shouldRetryAfterFailure(runAttemptCount: Int) = shouldRetryNotificationAction(runAttemptCount)

        /** Separates explicit card dismissal from cursor-only cleanup for the same message. */
        internal fun notificationMarkReadWorkName(
            action: NotificationAction,
            dismissCard: Boolean = true,
        ): String {
            val suffix = if (dismissCard) "" else "_cursor"
            return "notification_mark_read_${notificationActionTargetDigest(action)}$suffix"
        }

        /** Records whether this action owns card dismissal along with its read cursor and tap timestamp. */
        internal fun notificationMarkReadRequest(
            action: NotificationAction,
            dismissCard: Boolean = true,
            actionStartedAtMs: Long = 0L,
        ): OneTimeWorkRequest {
            val input =
                Data
                    .Builder()
                    .putAll(NotificationActionWorkData.encode(action))
                    .putBoolean(DISMISS_CARD_KEY, dismissCard)
                    .apply { if (actionStartedAtMs > 0L) putLong(KEY_ACTION_STARTED_AT_MS, actionStartedAtMs) }
                    .build()
            return notificationActionWorkRequest<NotificationMarkReadWorker>(
                action = action,
                input = input,
                requireNetwork = false,
            )
        }

        /** Returns the tap timestamp persisted with this work, or null when absent. */
        internal fun markReadActionStartedAtMs(data: Data): Long? =
            data
                .getLong(KEY_ACTION_STARTED_AT_MS, Long.MIN_VALUE)
                .takeIf { it > 0L }
    }
}

/**
 * Advances the native read cursor after an accepted reply or reaction, enqueuing a durable
 * cursor-only [NotificationMarkReadWorker] retry whenever a valid target is blocked by App Lock
 * or fails transiently and [allowRetryEnqueue] still permits follow-up work.
 */
internal suspend fun markReadAfterNotificationSend(
    context: Context,
    appState: WhiteNoiseAppState,
    action: NotificationAction,
    allowRetryEnqueue: () -> Boolean = { true },
): Boolean {
    val (outcome, retryAllowed) =
        withContext(Dispatchers.Main.immediate) {
            val readOutcome =
                appState.markNotificationMessageReadIfAllowed(
                    accountRef = action.target.accountRef,
                    groupIdHex = action.target.groupIdHex,
                    messageIdHex = action.target.messageIdHex.orEmpty(),
                )
            readOutcome to !appState.isNotificationMarkReadRetrySuppressed(action.target.accountRef)
        }
    return when (outcome) {
        NotificationMarkReadOutcome.Marked -> true
        is NotificationMarkReadOutcome.RetryableOrLocked ->
            if (allowRetryEnqueue() && retryAllowed) {
                NotificationMarkReadWorker.enqueue(
                    context,
                    action.copy(kind = NotificationActionKind.MARK_READ),
                    dismissCard = false,
                )
            } else {
                false
            }
        NotificationMarkReadOutcome.Invalid -> false
    }
}
