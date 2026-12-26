package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.pushWakeRecoveryAllowed
import dev.ipf.whitenoise.android.state.runPushWakeRecoveryAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Network-constrained one-shot owner; WorkManager supplies its wake lock and retry backoff. */
class PushWakeRecoveryWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /**
     * Performs at most one native attempt. Reopens a spent episode only when an edge during its cooldown owes it,
     * and leaves other spent or unavailable work for an external trigger.
     */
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
            schedule = { PushWakeRecoveryScheduler.schedule(applicationContext, caller = id) },
        )
}

/**
 * Testable worker lifetime contract, including an independent finite bound on storage/bootstrap failures.
 * Every non-fatal initialization/runtime exception consumes the same bounded retry budget, except a failed attempt
 * that spent the durable budget, which parks as any spent run does.
 * A reopen owed by a wake, unlock or network return during the exhausted cooldown is spent here once it ends (#6391).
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
    var loaded: PushTokenStore? = null
    return try {
        val store = loadStore().also { loaded = it }
        // Spends an owed reopen once the cooldown has ended, before any budget check reads the episode.
        reopenOwedPushWakeEpisode(store, runAttemptCount, nowMs(), schedule) ?: when {
            !store.pushWakeCatchUpPending() -> Result.success()
            store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> parkSpentPushWake(store, schedule)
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
        retryUnlessSpent(loaded, schedule)
    }
}

/**
 * Reopens an episode whose cooldown owes one, and returns the result that ends this run, or null to carry on. A request
 * that has already retried has fewer runs left than the new episode's four attempts, so it hands the episode to a
 * fresh request instead of starting it. It hands off only after the reopen commits, so a reopen that fails to persist
 * retries within this request's runs and never chains fresh requests. If the hand-off fails, this request runs it.
 */
private fun reopenOwedPushWakeEpisode(
    store: PushTokenStore,
    runAttemptCount: Int,
    nowMs: Long,
    schedule: () -> Boolean,
): Result? {
    val handOff = runAttemptCount > 0 && store.pushWakeReopenDue(nowMs)
    return when {
        !store.reopenRequestedPushWakeEpisode(nowMs) -> {
            PushWakeDiagnostics.event(PushWakeEvent.PersistenceFailed)
            Result.retry()
        }
        handOff && schedule() -> Result.success()
        else -> null
    }
}

/**
 * A failure that spent the durable budget parks instead of retrying. A WorkManager retry at the run cap would take in
 * a wake during the cooldown and then exit without reading it. Earlier failures keep the bounded retry.
 */
private fun retryUnlessSpent(
    store: PushTokenStore?,
    schedule: () -> Boolean,
): Result =
    runCatching {
        if (store != null && store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS) {
            parkSpentPushWake(store, schedule)
        } else {
            Result.retry()
        }
    }.getOrDefault(Result.retry())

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
        !store.pushWakeCatchUpPending() -> Result.success()
        store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> parkSpentPushWake(store, schedule)
        store.pushWakeRetryDelay(nowMs()) > 0L -> Result.retry()
        // A newer wake after success needs an immediate fresh successor, not an artificial debounce.
        schedule() -> Result.success()
        else -> Result.retry()
    }
}

/**
 * Parks spent work for an external trigger. When an edge during the cooldown owes a reopen, hands it to one
 * successor timed for the cooldown's end instead, since this run is still inside it.
 */
private fun parkSpentPushWake(
    store: PushTokenStore,
    schedule: () -> Boolean,
): Result =
    when {
        !store.pushWakeReopenRequested() -> Result.success()
        schedule() -> Result.success()
        else -> Result.retry()
    }
