package dev.ipf.whitenoise.android.notifications

import android.app.Service
import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.pushWakeRecoveryAllowed
import dev.ipf.whitenoise.android.state.runPushWakeRecoveryAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Network-constrained one-shot owner; WorkManager supplies its wake lock and retry backoff. */
class PushWakeRecoveryWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /** Performs at most one native attempt and leaves exhausted/unavailable work for an external trigger. */
    override suspend fun doWork(): Result =
        executePushWakeWork(
            runAttemptCount = runAttemptCount,
            loadStore = { withContext(Dispatchers.IO) { PushTokenStore.create(applicationContext) } },
            recoveryAllowed = {
                withContext(Dispatchers.Main.immediate) {
                    (applicationContext as? WhiteNoiseApplication)?.appState?.pushWakeRecoveryAllowed() == true
                }
            },
            recover = {
                withContext(Dispatchers.Main.immediate) {
                    (applicationContext as WhiteNoiseApplication).appState.runPushWakeRecoveryAttempt()
                }
            },
            schedule = { PushWakeRecoveryScheduler.schedule(applicationContext) },
        )
}

/**
 * Testable worker lifetime contract, including an independent finite bound on storage/bootstrap failures.
 * Every non-fatal initialization/runtime exception consumes the same bounded retry budget.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun executePushWakeWork(
    runAttemptCount: Int,
    loadStore: suspend () -> PushTokenStore,
    recoveryAllowed: suspend () -> Boolean,
    recover: suspend () -> Unit,
    schedule: () -> Boolean,
    nowMs: () -> Long = System::currentTimeMillis,
): Result {
    if (runAttemptCount >= PUSH_WAKE_MAX_ATTEMPTS) return Result.success()
    return try {
        val store = loadStore()
        when {
            !store.pushWakeCatchUpPending() || store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> Result.success()
            store.pushWakeRetryDelay(nowMs()) > 0L -> Result.retry()
            !recoveryAllowed() -> Result.success()
            else -> finishPushWakeWork(store, recover, schedule, nowMs)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: Error) {
        throw fatal
    } catch (_: Exception) {
        PushWakeDiagnostics.event(PushWakeEvent.AttemptFailed)
        Result.retry()
    }
}

/** Converts one attempt into a terminal result or backoff without growing a chain on failure. */
private suspend fun finishPushWakeWork(
    store: PushTokenStore,
    recover: suspend () -> Unit,
    schedule: () -> Boolean,
    nowMs: () -> Long,
): Result {
    PushWakeDiagnostics.event(PushWakeEvent.WorkerStarted)
    recover()
    return when {
        !store.pushWakeCatchUpPending() || store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> Result.success()
        store.pushWakeRetryDelay(nowMs()) > 0L -> Result.retry()
        // A newer wake after success needs an immediate fresh successor, not an artificial debounce.
        schedule() -> Result.success()
        else -> Result.retry()
    }
}

internal fun shouldStopAfterOneShotForegroundStart(
    oneShotRequested: Boolean,
    backgroundConnectionEnabled: Boolean,
): Boolean = oneShotRequested && !backgroundConnectionEnabled

internal fun isOneShotForegroundStart(
    syncNativePushRegistrationRequested: Boolean,
    trigger: ForegroundStartTrigger,
): Boolean = syncNativePushRegistrationRequested || trigger == ForegroundStartTrigger.PushWake

/**
 * Native-push sync one-shots recover through their persisted pending flag when Keep Connected is known off.
 * Push wakes stay [Service.START_STICKY] while the service owns the wake so process death mid-drain still
 * triggers interrupted-wake recovery before `PushWakeRecoveryWorker` is enqueued.
 */
internal fun foregroundStartReturnMode(
    syncNativePushRegistrationRequested: Boolean,
    trigger: ForegroundStartTrigger,
    pendingUserOwnedStart: Boolean,
    backgroundConnectionEnabled: Boolean?,
): Int {
    val nativeSyncOnly = syncNativePushRegistrationRequested && trigger != ForegroundStartTrigger.PushWake
    return if (nativeSyncOnly && !pendingUserOwnedStart && backgroundConnectionEnabled == false) {
        Service.START_NOT_STICKY
    } else {
        Service.START_STICKY
    }
}

/**
 * Serializes query plus committed enqueue across all callback/lifecycle callers.
 * RUNNING includes the interval between doWork returning and its database completion.
 * A queued leaf reads the newest marker; otherwise append exactly one successor.
 * No worker returns failure: exhaustion is success with an unresolved durable marker.
 */
internal object PushWakeRecoveryScheduler {
    internal const val WORK_NAME = "push-wake-recovery"
    private val lock = Any()

    /** Confirms a durable queued owner, or reports failure while retaining the obligation. Call off main. */
    fun schedule(
        context: Context,
        expedited: Boolean = false,
    ): Boolean =
        runCatching {
            schedule(
                store = PushTokenStore.create(context),
                states = {
                    WorkManager
                        .getInstance(context)
                        .getWorkInfosForUniqueWork(WORK_NAME)
                        .get()
                        .map { it.state }
                },
                enqueue = { delayMs ->
                    WorkManager
                        .getInstance(context)
                        .enqueueUniqueWork(
                            WORK_NAME,
                            ExistingWorkPolicy.APPEND_OR_REPLACE,
                            pushWakeWorkRequest(expedited, Build.VERSION.SDK_INT, delayMs),
                        ).result
                        .get()
                },
            )
        }.getOrElse {
            PushWakeDiagnostics.event(PushWakeEvent.ScheduleFailed)
            false
        }

    /** Injectable transaction boundary used by both real database integration and deterministic race tests. */
    internal fun schedule(
        store: PushTokenStore,
        states: () -> List<WorkInfo.State>,
        enqueue: (Long) -> Unit,
    ): Boolean =
        synchronized(lock) {
            runCatching {
                val exhausted = store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS
                if (!store.pushWakeCatchUpPending() || exhausted) return@synchronized true
                if (!hasQueuedPushWake(states())) enqueue(store.pushWakeRetryDelay(System.currentTimeMillis()))
                PushWakeDiagnostics.event(PushWakeEvent.Scheduled)
            }.onFailure { PushWakeDiagnostics.event(PushWakeEvent.ScheduleFailed) }.isSuccess
        }
}

/** A running or finishing worker cannot promise to observe a newer generation. */
internal fun hasQueuedPushWake(states: List<WorkInfo.State>): Boolean =
    states.any { state ->
        state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.BLOCKED
    }

/** Builds one connected-network request; quota rejection downgrades to regular work. */
internal fun pushWakeWorkRequest(
    expedited: Boolean,
    sdk: Int,
    delayMs: Long = 0L,
): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<PushWakeRecoveryWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, PUSH_WAKE_BACKOFF_MS, TimeUnit.MILLISECONDS)
        .apply {
            if (delayMs > 0L) {
                setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            } else if (mayExpeditePushWake(expedited, sdk)) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()
