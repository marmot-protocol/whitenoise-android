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

/**
 * First wait between retries. WorkManager doubles it after every failed attempt, up to
 * [androidx.work.WorkRequest.MAX_BACKOFF_MILLIS] (five hours), and keeps retrying at that pace (#6353).
 */
internal const val NATIVE_PUSH_REGISTRATION_SYNC_BACKOFF_MS = 30_000L
internal const val NATIVE_PUSH_SYNC_FGS_BACKUP_DELAY_MS = 15_000L
private const val NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX = "native_push_registration_sync_gen:"

/** WorkManager tag binding a queued sync request to one durable rotation generation (#5384). */
internal fun nativePushRegistrationSyncGenerationTag(generation: Long): String =
    buildString {
        append(NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX)
        append(generation)
    }

/** The generation a request with these [tags] was made for, or null when it carries none. */
private fun requestedNativePushSyncGeneration(tags: Set<String>): Long? =
    tags
        .firstOrNull { it.startsWith(NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX) }
        ?.removePrefix(NATIVE_PUSH_SYNC_GENERATION_TAG_PREFIX)
        ?.toLongOrNull()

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
    /** Bootstraps when needed and drains pending native push registration sync, retrying until it is done. */
    override suspend fun doWork(): Result =
        executeNativePushRegistrationSyncWork(
            loadStore = { withContext(Dispatchers.IO) { PushTokenStore.create(applicationContext) } },
            canPostNotifications = { notificationPermissionGranted(applicationContext) },
            isSyncPending = { store -> withContext(Dispatchers.IO) { store.nativePushRegistrationSyncPending() } },
            requestedGeneration = requestedNativePushSyncGeneration(tags),
            generation = { store -> withContext(Dispatchers.IO) { store.nativePushRegistrationSyncGeneration() } },
            recordAttempt = { store ->
                withContext(Dispatchers.IO) { store.recordNativePushRegistrationSyncAttempt() }
            },
            scheduleSuccessor = {
                withContext(Dispatchers.IO) { NativePushRegistrationSyncScheduler.schedule(applicationContext) }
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
 * Idle or permission-blocked runs never touch [WhiteNoiseApplication.appState] and end the work. A run that leaves
 * the sync pending retries, at WorkManager's growing interval, for as long as an account still needs the token.
 * A token rotated since [requestedGeneration], even just before the run, gets its own request with a fresh interval
 * instead of inheriting this one's.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun executeNativePushRegistrationSyncWork(
    loadStore: suspend () -> PushTokenStore,
    canPostNotifications: () -> Boolean = { true },
    isSyncPending: suspend (PushTokenStore) -> Boolean = { it.nativePushRegistrationSyncPending() },
    requestedGeneration: Long? = null,
    generation: suspend (PushTokenStore) -> Long = { it.nativePushRegistrationSyncGeneration() },
    recordAttempt: suspend (PushTokenStore) -> Int = { it.recordNativePushRegistrationSyncAttempt() },
    scheduleSuccessor: suspend () -> Boolean = { false },
    syncRegistration: suspend () -> Unit,
): Result =
    try {
        val store = loadStore()
        if (!isSyncPending(store) || !canPostNotifications()) {
            Result.success()
        } else {
            val startedGeneration = requestedGeneration ?: generation(store)
            recordAttempt(store)
            try {
                syncRegistration()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The marker is still pending, so the check below decides how to retry.
            }
            when {
                !isSyncPending(store) -> Result.success()
                generation(store) != startedGeneration && scheduleSuccessor() -> Result.success()
                else -> Result.retry()
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.retry()
    }

/**
 * Serializes query plus committed enqueue for durable native-push registration sync.
 * Replaces queued work from an older rotation generation so a new token never waits out an old token's
 * grown retry interval, keeps current queued work so its interval keeps growing, refuses to enqueue when
 * notification permission is missing, and skips active `RUNNING` work on passive startup scans so
 * WorkManager cold starts never self-feed an unbounded chain.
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
                if (!canPostNotifications()) return@synchronized false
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
 * True when an `ENQUEUED` request for [currentGeneration], or a fresh `BLOCKED` successor
 * (`runAttemptCount == 0`) behind a `RUNNING` worker, already covers pending sync. A successor behind work that
 * waits for its next retry does not, because it could be held up for that whole interval. Passive
 * startup scans also treat a `RUNNING` worker as covering so cold starts do not self-feed successors.
 */
internal fun hasActiveNativePushRegistrationSync(
    work: List<NativePushSyncWorkSnapshot>,
    currentGeneration: Long,
    includeRunning: Boolean = false,
): Boolean {
    val expectedTag = nativePushRegistrationSyncGenerationTag(currentGeneration)
    val anyRunning = work.any { it.state == WorkInfo.State.RUNNING }
    return work.any { entry ->
        val currentEnqueued = entry.state == WorkInfo.State.ENQUEUED && expectedTag in entry.tags
        val freshBlockedSuccessor =
            anyRunning && entry.state == WorkInfo.State.BLOCKED && entry.runAttemptCount == 0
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
