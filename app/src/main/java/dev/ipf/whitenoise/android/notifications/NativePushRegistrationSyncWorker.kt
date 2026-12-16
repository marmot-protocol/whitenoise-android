package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.canSyncNativePushImmediately
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal const val NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS = 4
internal const val NATIVE_PUSH_REGISTRATION_SYNC_BACKOFF_MS = 30_000L

/**
 * Durable connected-network fallback for rotated FCM token registration sync (#5384).
 * Runs when Android rejects a background foreground-service start or a warm rotation fails transiently.
 */
class NativePushRegistrationSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /** Bootstraps when needed and drains pending native push registration sync within a bounded retry budget. */
    override suspend fun doWork(): Result =
        executeNativePushRegistrationSyncWork(
            runAttemptCount = runAttemptCount,
            loadStore = { withContext(Dispatchers.IO) { PushTokenStore.create(applicationContext) } },
            isSyncPending = { store -> withContext(Dispatchers.IO) { store.nativePushRegistrationSyncPending() } },
            syncRegistration = {
                val app = applicationContext as? WhiteNoiseApplication ?: return@executeNativePushRegistrationSyncWork
                withContext(Dispatchers.Main.immediate) {
                    val appState = app.appState
                    if (appState.canSyncNativePushImmediately()) {
                        appState.syncNativePushRegistrationIfEnabled()
                    } else {
                        appState.ensureNotificationRuntimeStarted()
                    }
                }
            },
        )
}

/**
 * Testable worker lifetime contract for durable native-push registration sync.
 * Idle runs never touch [WhiteNoiseApplication.appState]; bounded retries preserve the durable marker
 * instead of returning `Result.failure()` and poisoning the unique work chain.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun executeNativePushRegistrationSyncWork(
    runAttemptCount: Int,
    loadStore: suspend () -> PushTokenStore,
    isSyncPending: suspend (PushTokenStore) -> Boolean = { it.nativePushRegistrationSyncPending() },
    syncRegistration: suspend () -> Unit,
): Result {
    if (runAttemptCount >= NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS) return Result.success()
    return try {
        val store = loadStore()
        if (!isSyncPending(store)) {
            Result.success()
        } else {
            syncRegistration()
            if (isSyncPending(store)) Result.retry() else Result.success()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: Error) {
        throw fatal
    } catch (_: Exception) {
        Result.retry()
    }
}

/**
 * Serializes query plus committed enqueue for durable native-push registration sync.
 * Keeps at most one queued successor behind an active worker so bursts never grow an unbounded chain.
 */
internal object NativePushRegistrationSyncScheduler {
    internal const val WORK_NAME = "native-push-registration-sync"
    private val lock = Any()

    /** Enqueues connected-network sync work when a registration sync marker is pending. Call off main. */
    fun schedule(context: Context): Boolean =
        runCatching {
            val appContext = context.applicationContext
            schedule(
                store = PushTokenStore.create(appContext),
                states = {
                    WorkManager
                        .getInstance(appContext)
                        .getWorkInfosForUniqueWork(WORK_NAME)
                        .get()
                        .map { it.state }
                },
                enqueue = {
                    WorkManager
                        .getInstance(appContext)
                        .enqueueUniqueWork(
                            WORK_NAME,
                            ExistingWorkPolicy.APPEND_OR_REPLACE,
                            nativePushRegistrationSyncWorkRequest(),
                        ).result
                        .get()
                },
            )
        }.getOrDefault(false)

    /** Injectable transaction boundary used by both real WorkManager database and deterministic race tests. */
    internal fun schedule(
        store: PushTokenStore,
        states: () -> List<WorkInfo.State>,
        enqueue: () -> Unit,
    ): Boolean =
        synchronized(lock) {
            runCatching {
                if (!store.nativePushRegistrationSyncPending()) return@synchronized true
                if (!hasQueuedNativePushRegistrationSync(states())) enqueue()
            }.isSuccess
        }
}

/** A running or finishing worker cannot promise to observe a newer token rotation. */
internal fun hasQueuedNativePushRegistrationSync(states: List<WorkInfo.State>): Boolean =
    states.any { state ->
        state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.BLOCKED
    }

/** Builds one connected-network request with exponential backoff for durable token re-registration. */
internal fun nativePushRegistrationSyncWorkRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<NativePushRegistrationSyncWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(
            BackoffPolicy.EXPONENTIAL,
            NATIVE_PUSH_REGISTRATION_SYNC_BACKOFF_MS,
            TimeUnit.MILLISECONDS,
        ).build()
