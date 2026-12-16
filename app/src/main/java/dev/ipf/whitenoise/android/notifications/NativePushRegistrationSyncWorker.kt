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
internal const val NATIVE_PUSH_SYNC_FGS_BACKUP_DELAY_MS = 15_000L
private const val NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX = "native_push_registration_sync_gen:"

/** WorkManager tag binding a queued sync request to one durable rotation generation (#5384). */
internal fun nativePushRegistrationSyncGenerationTag(generation: Long): String =
    buildString {
        append(NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX)
        append(generation)
    }

/** Minimal WorkManager item projection used for generation-aware deduplication and replacement. */
internal data class NativePushSyncWorkSnapshot(
    val state: WorkInfo.State,
    val runAttemptCount: Int = 0,
    val tags: Set<String> = emptySet(),
)

/**
 * Durable connected-network fallback for rotated FCM token registration sync (#5384).
 * Runs when Android rejects a background foreground-service start, reclaims the process before
 * foreground promotion, or a warm rotation fails transiently.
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
            canPostNotifications = { notificationPermissionGranted(applicationContext) },
            isSyncPending = { store -> withContext(Dispatchers.IO) { store.nativePushRegistrationSyncPending() } },
            durableAttempts = { store -> withContext(Dispatchers.IO) { store.nativePushRegistrationSyncAttempts() } },
            recordAttempt = { store ->
                withContext(Dispatchers.IO) { store.recordNativePushRegistrationSyncAttempt() }
            },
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
 * Idle, exhausted, or permission-blocked runs never touch [WhiteNoiseApplication.appState]; the final
 * failed attempt returns `Result.success()` so WorkManager never retains an exhausted `ENQUEUED` backoff
 * job that could swallow a later token rotation, while keeping the durable pending marker intact.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun executeNativePushRegistrationSyncWork(
    runAttemptCount: Int,
    loadStore: suspend () -> PushTokenStore,
    canPostNotifications: () -> Boolean = { true },
    isSyncPending: suspend (PushTokenStore) -> Boolean = { it.nativePushRegistrationSyncPending() },
    durableAttempts: suspend (PushTokenStore) -> Int = { it.nativePushRegistrationSyncAttempts() },
    recordAttempt: suspend (PushTokenStore) -> Int = { it.recordNativePushRegistrationSyncAttempt() },
    syncRegistration: suspend () -> Unit,
): Result {
    if (runAttemptCount >= NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS) return Result.success()
    var recordedAttempt = 0
    return try {
        val store = loadStore()
        val eligible =
            isSyncPending(store) &&
                durableAttempts(store) < NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS &&
                canPostNotifications()
        if (!eligible) {
            Result.success()
        } else {
            recordedAttempt = recordAttempt(store)
            syncRegistration()
            if (!isSyncPending(store)) {
                Result.success()
            } else {
                retryOrExhaustNativePushSync(runAttemptCount, recordedAttempt)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: Error) {
        throw fatal
    } catch (_: Exception) {
        retryOrExhaustNativePushSync(runAttemptCount, recordedAttempt)
    }
}

/** Returns `Result.success()` on the final attempt so WorkManager drops the exhausted job instead of parking it. */
private fun retryOrExhaustNativePushSync(
    runAttemptCount: Int,
    durableAttemptAfterReservation: Int,
): Result {
    val exhausted =
        runAttemptCount >= NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1 ||
            durableAttemptAfterReservation >= NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS
    return if (exhausted) Result.success() else Result.retry()
}

/**
 * Serializes query plus committed enqueue for durable native-push registration sync.
 * Replaces queued work from an older rotation generation (or exhausted retry count) so a new token
 * never inherits a nearly-exhausted `runAttemptCount`, refuses to enqueue when durable attempts are
 * exhausted or notification permission is missing, and skips active `RUNNING` work on passive startup
 * scans so WorkManager cold starts never self-feed an unbounded chain.
 */
internal object NativePushRegistrationSyncScheduler {
    internal const val WORK_NAME = "native-push-registration-sync"
    private val lock = Any()

    /** Enqueues connected-network sync work when pending and admitted. Call off main. */
    fun schedule(
        context: Context,
        initialDelayMs: Long = 0L,
        passiveRecovery: Boolean = false,
    ): Boolean =
        runCatching {
            val appContext = context.applicationContext
            schedule(
                store = PushTokenStore.create(appContext),
                canPostNotifications = { notificationPermissionGranted(appContext) },
                work = {
                    WorkManager
                        .getInstance(appContext)
                        .getWorkInfosForUniqueWork(WORK_NAME)
                        .get()
                        .map { NativePushSyncWorkSnapshot(it.state, it.runAttemptCount, it.tags) }
                },
                passiveRecovery = passiveRecovery,
                enqueue = { policy, generation ->
                    WorkManager
                        .getInstance(appContext)
                        .enqueueUniqueWork(
                            WORK_NAME,
                            policy,
                            nativePushRegistrationSyncWorkRequest(generation, initialDelayMs),
                        ).result
                        .get()
                },
            )
        }.getOrDefault(false)

    /** Injectable transaction boundary used by both real WorkManager database and deterministic race tests. */
    @Suppress("ReturnCount")
    internal fun schedule(
        store: PushTokenStore,
        canPostNotifications: () -> Boolean = { true },
        work: () -> List<NativePushSyncWorkSnapshot>,
        passiveRecovery: Boolean = false,
        enqueue: (ExistingWorkPolicy, Long) -> Unit,
    ): Boolean =
        synchronized(lock) {
            runCatching {
                if (!store.nativePushRegistrationSyncPending()) return@synchronized true
                val exhausted =
                    store.nativePushRegistrationSyncAttempts() >= NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS
                if (exhausted || !canPostNotifications()) return@synchronized false
                val generation = store.nativePushRegistrationSyncGeneration()
                val existing = work()
                if (hasActiveNativePushRegistrationSync(existing, generation, includeRunning = passiveRecovery)) {
                    return@synchronized true
                }
                val policy =
                    if (existing.any { it.state == WorkInfo.State.RUNNING }) {
                        ExistingWorkPolicy.APPEND_OR_REPLACE
                    } else {
                        ExistingWorkPolicy.REPLACE
                    }
                enqueue(policy, generation)
            }.isSuccess
        }
}

/**
 * True when an `ENQUEUED` request for [currentGeneration] with remaining budget, or a fresh `BLOCKED`
 * successor (`runAttemptCount == 0`) behind an active worker, already covers pending sync. Passive
 * startup scans also treat a `RUNNING` worker as covering so cold starts do not self-feed successors.
 */
internal fun hasActiveNativePushRegistrationSync(
    work: List<NativePushSyncWorkSnapshot>,
    currentGeneration: Long,
    includeRunning: Boolean = false,
): Boolean {
    val expectedTag = nativePushRegistrationSyncGenerationTag(currentGeneration)
    return work.any { entry ->
        val currentEnqueued =
            entry.state == WorkInfo.State.ENQUEUED &&
                expectedTag in entry.tags &&
                entry.runAttemptCount < NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS
        val freshBlockedSuccessor =
            entry.state == WorkInfo.State.BLOCKED &&
                entry.runAttemptCount == 0
        val running = includeRunning && entry.state == WorkInfo.State.RUNNING
        currentEnqueued || freshBlockedSuccessor || running
    }
}

/** Builds one generation-tagged connected-network request with exponential backoff and optional delay. */
internal fun nativePushRegistrationSyncWorkRequest(
    generation: Long = 0L,
    initialDelayMs: Long = 0L,
): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<NativePushRegistrationSyncWorker>()
        .addTag(nativePushRegistrationSyncGenerationTag(generation))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(
            BackoffPolicy.EXPONENTIAL,
            NATIVE_PUSH_REGISTRATION_SYNC_BACKOFF_MS,
            TimeUnit.MILLISECONDS,
        ).apply {
            if (initialDelayMs > 0L) setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
        }.build()
