package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.BadPaddingException
import javax.crypto.IllegalBlockSizeException

/** Total attempts a notification action worker makes before a failure becomes terminal. */
internal const val NOTIFICATION_ACTION_MAX_ATTEMPTS = 3

/** Base delay for the exponential WorkManager backoff between notification action attempts. */
internal const val NOTIFICATION_ACTION_BACKOFF_DELAY_SECONDS = 30L

/**
 * Canonical SHA-256 hex digest of an action's account, group, and message target. Mark-read work also includes
 * [NotificationAction.readThroughMessageIdHex] so distinct read cutoffs do not collide under `KEEP`, while Reply and
 * quick reaction keep send deduplication keyed on the target message alone.
 */
internal fun notificationActionTargetDigest(action: NotificationAction): String {
    val readThroughSuffix =
        if (action.kind == NotificationActionKind.MARK_READ) {
            action.readThroughMessageIdHex
                ?.takeIf { it.isNotBlank() }
                ?.let { "\u0000$it" }
                .orEmpty()
        } else {
            ""
        }
    val canonical =
        "${action.target.accountRef}\u0000${action.target.groupIdHex}\u0000" +
            "${action.target.messageIdHex.orEmpty()}$readThroughSuffix"
    return sha256(canonical.toByteArray()).toHex()
}

/** Whether another attempt remains after zero-based [attempt]; legacy plaintext work is never retried. */
internal fun shouldRetryNotificationAction(
    attempt: Int,
    containsLegacyPlaintext: Boolean = false,
): Boolean = !containsLegacyPlaintext && attempt < NOTIFICATION_ACTION_MAX_ATTEMPTS - 1

/** Whether [failure] or a cause is a deterministic decrypt failure that retrying cannot fix. */
internal fun isTerminalNotificationCryptoFailure(failure: Throwable): Boolean =
    generateSequence(failure) { current -> current.cause?.takeUnless { it === current } }.any {
        it is IllegalArgumentException || it is BadPaddingException || it is IllegalBlockSizeException
    }

/** Whether a crypto [failure] is transient and [operationFailureAttempt] is still within the retry budget. */
internal fun shouldRetryNotificationCryptoFailure(
    failure: Throwable,
    operationFailureAttempt: Int,
): Boolean = !isTerminalNotificationCryptoFailure(failure) && shouldRetryNotificationAction(operationFailureAttempt)

/** Retries transient keystore failures within budget and clears retry state on terminal crypto failures. */
internal fun notificationCryptoFailureResult(
    failure: Throwable,
    retryStore: NotificationActionRetryStore,
    retryKey: String,
    logTag: String,
    logMessage: String,
): ListenableWorker.Result {
    Log.w(logTag, logMessage)
    val attempt =
        if (isTerminalNotificationCryptoFailure(failure)) null else retryStore.recordOperationFailureAttempt(retryKey)
    return if (attempt != null && shouldRetryNotificationCryptoFailure(failure, attempt)) {
        ListenableWorker.Result.retry()
    } else {
        retryStore.clear(retryKey)
        ListenableWorker.Result.failure()
    }
}

/** Defers action work while App Lock is active within the lock-wait window, running [onExpired] once expired. */
internal suspend fun deferNotificationActionForLock(
    retryStore: NotificationActionRetryStore,
    retryKey: String,
    containsLegacyPlaintext: Boolean = false,
    onExpired: suspend () -> ListenableWorker.Result,
): ListenableWorker.Result =
    if (
        !containsLegacyPlaintext &&
        retryStore.shouldDeferForLock(retryKey, NotificationActionRetryStore.MAXIMUM_LOCK_WAIT_MILLIS)
    ) {
        ListenableWorker.Result.retry()
    } else {
        onExpired()
    }

/** Reads App Lock's notification-action gate on the main thread, where AppState is confined. */
internal suspend fun notificationActionsAllowed(application: WhiteNoiseApplication): Boolean =
    withContext(Dispatchers.Main.immediate) { application.appState.appLock.notificationActionsAllowed }

/** Builds an account-tagged WorkManager request with standard exponential backoff and optional network constraint. */
internal inline fun <reified W : CoroutineWorker> notificationActionWorkRequest(
    action: NotificationAction,
    input: Data,
    requestId: UUID? = null,
    requireNetwork: Boolean = true,
): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<W>()
        .apply {
            if (requestId != null) setId(requestId)
            // An unconstrained request runs immediately while offline, burns
            // NOTIFICATION_ACTION_MAX_ATTEMPTS against guaranteed failures in ~90s, and the
            // action is dropped. Defer the work until connectivity exists.
            if (requireNetwork) {
                setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            }
        }.addTag(notificationActionAccountTag(action.target.accountRef))
        .setInputData(input)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, NOTIFICATION_ACTION_BACKOFF_DELAY_SECONDS, TimeUnit.SECONDS)
        .build()

/** Records one failure attempt, retrying within budget or running [onTerminal] once exhausted. */
internal suspend fun retryOrFinalizeNotificationAction(
    retryStore: NotificationActionRetryStore,
    retryKey: String,
    containsLegacyPlaintext: Boolean = false,
    onTerminal: suspend () -> ListenableWorker.Result,
): ListenableWorker.Result {
    val attempt = retryStore.recordOperationFailureAttempt(retryKey)
    return if (attempt != null && shouldRetryNotificationAction(attempt, containsLegacyPlaintext)) {
        ListenableWorker.Result.retry()
    } else {
        onTerminal()
    }
}

/** Shows a long toast with [message] on the main thread. */
internal suspend fun showNotificationActionToast(
    context: Context,
    @StringRes message: Int,
) {
    withContext(Dispatchers.Main.immediate) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}

/** Runs an enqueue block, preserving cancellation and logging non-cancellation failures. */
internal suspend fun enqueueNotificationAction(
    logTag: String,
    logMessage: String,
    block: suspend () -> Boolean,
): Boolean =
    runCatchingCancellable { block() }
        .onFailure { Log.w(logTag, logMessage) }
        .getOrDefault(false)
