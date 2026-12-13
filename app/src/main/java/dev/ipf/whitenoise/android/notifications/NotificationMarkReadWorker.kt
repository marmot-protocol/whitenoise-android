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
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.markNotificationMessageReadIfAllowed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
                ?.takeIf { it.kind == NotificationActionKind.MARK_READ }
                ?: return Result.failure().also { retryStore.clear(retryKey) }
        if (!notificationActionsAllowed(application)) return lockedMarkReadResult(retryStore, retryKey)
        if (retryStore.operationFailureCount(retryKey) >= NOTIFICATION_ACTION_MAX_ATTEMPTS) {
            return Result.failure().also { retryStore.clear(retryKey) }
        }
        return try {
            // Capture the baseline before the round-trip so a newer message,
            // reaction, or mention arriving meanwhile keeps its notification.
            val dismissBaselineMs = System.currentTimeMillis()
            val markedRead =
                withContext(Dispatchers.Main.immediate) {
                    application.appState.ensureNotificationRuntimeStarted()
                    if (!application.appState.appLock.notificationActionsAllowed) return@withContext null
                    application.appState.markNotificationMessageReadIfAllowed(
                        accountRef = action.target.accountRef,
                        groupIdHex = action.target.groupIdHex,
                        messageIdHex = action.target.messageIdHex.orEmpty(),
                    )
                }
            if (markedRead == null) return lockedMarkReadResult(retryStore, retryKey)
            if (!markedRead) return markReadFailureResult(retryStore, retryKey)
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
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (throwable: Throwable) {
            notificationWarning(TAG, "mark-read worker failed", throwable) {
                "group=${action.target.groupIdHex.take(8)}"
            }
            markReadFailureResult(retryStore, retryKey)
        }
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

        /** Keeps repeated actions durable, with a distinct key for a cursor-only update after sending. */
        suspend fun enqueue(
            context: Context,
            action: NotificationAction,
            dismissCard: Boolean = true,
        ): Boolean =
            enqueueNotificationAction(TAG, "notification_mark_read_enqueue_failed") {
                WorkManager
                    .getInstance(context.applicationContext)
                    .enqueueUniqueWork(
                        notificationMarkReadWorkName(action, dismissCard),
                        ExistingWorkPolicy.KEEP,
                        notificationMarkReadRequest(action, dismissCard),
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

        /** Records whether this action owns card dismissal along with its read cursor. */
        internal fun notificationMarkReadRequest(
            action: NotificationAction,
            dismissCard: Boolean = true,
        ): OneTimeWorkRequest {
            val input =
                Data
                    .Builder()
                    .putAll(NotificationActionWorkData.encode(action))
                    .putBoolean(DISMISS_CARD_KEY, dismissCard)
                    .build()
            return notificationActionWorkRequest<NotificationMarkReadWorker>(
                action = action,
                input = input,
                requireNetwork = false,
            )
        }
    }
}

/** Defers a denied read independently after a reply or reaction has already been accepted. */
internal suspend fun markReadAfterNotificationSend(
    context: Context,
    appState: WhiteNoiseAppState,
    action: NotificationAction,
): Boolean {
    val markedRead =
        withContext(Dispatchers.Main.immediate) {
            appState.markNotificationMessageReadIfAllowed(
                accountRef = action.target.accountRef,
                groupIdHex = action.target.groupIdHex,
                messageIdHex = action.target.messageIdHex.orEmpty(),
            )
        }
    return markedRead ?: NotificationMarkReadWorker.enqueue(
        context,
        action.copy(kind = NotificationActionKind.MARK_READ),
        dismissCard = false,
    )
}
