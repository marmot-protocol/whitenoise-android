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
 * The run cap never ends owed work unread: a run past it reads the store and hands the episode to a fresh request.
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
    if (runAttemptCount >= PUSH_WAKE_MAX_ATTEMPTS) return handOffAtRunCap(loadStore, schedule)
    var loaded: PushTokenStore? = null
    return try {
        val store = loadStore().also { loaded = it }
        // Spends an owed reopen once the cooldown has ended, before any budget check reads the episode.
        reopenOwedPushWakeEpisode(store, runAttemptCount, nowMs(), schedule) ?: when {
            !store.pushWakeCatchUpPending() -> Result.success()
            store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> parkSpentPushWake(store, schedule)
            store.pushWakeRetryDelay(nowMs()) > 0L -> retryOrHandOff(store, runAttemptCount, schedule)
            !recoveryAllowed() -> Result.success()
            else -> finishPushWakeWork(store, runAttemptCount, recover, schedule, nowMs)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: Error) {
        throw fatal
    } catch (_: Exception) {
        PushWakeDiagnostics.event(PushWakeEvent.AttemptFailed)
        retryUnlessSpent(loaded, runAttemptCount, schedule, nowMs)
    }
}

/**
 * Reopens an episode whose cooldown owes one, and returns the result that ends this run, or null to carry on. A request
 * that has already retried has fewer runs left than the new episode's four attempts, so it hands the episode to a
 * fresh request instead of starting it. It hands off only after the reopen commits, so a reopen that fails to persist
 * retries within this request's runs and never chains fresh requests. If the hand-off fails, this request runs it, and
 * the run cap hands on whatever it leaves.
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
        handOff && store.handOffPushWake(schedule) == PushWakeHandOff.Queued -> Result.success()
        else -> null
    }
}

/**
 * A failure that spent the durable budget parks instead of retrying. A WorkManager retry at the run cap would take in
 * a wake during the cooldown and then exit without reading it. A failed attempt that left a backoff goes through
 * [retryOrHandOff]. Failures that never reached an attempt, such as a store or bootstrap error, keep the bounded retry.
 */
private fun retryUnlessSpent(
    store: PushTokenStore?,
    runAttemptCount: Int,
    schedule: () -> Boolean,
    nowMs: () -> Long,
): Result =
    runCatching {
        when {
            store == null -> Result.retry()
            store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> parkSpentPushWake(store, schedule)
            store.pushWakeRetryDelay(nowMs()) > 0L -> retryOrHandOff(store, runAttemptCount, schedule)
            else -> Result.retry()
        }
    }.getOrDefault(Result.retry())

/**
 * The run cap ends a request whatever the store says, so a run past it reads the store before it exits. An episode
 * still owed recovery goes to a fresh request, and an enqueue WorkManager rejects is retried by another run past the
 * cap, which never reaches native work. Each try spends the persisted hand-off budget, so these runs stop once it is
 * spent, leaving the logged, pending episode for the next external edge. A store that cannot load ends the request,
 * since a retry could not read it either.
 */
@Suppress("TooGenericExceptionCaught")
private suspend fun handOffAtRunCap(
    loadStore: suspend () -> PushTokenStore,
    schedule: () -> Boolean,
): Result =
    try {
        val store = loadStore()
        if (store.pushWakeRecoveryOwed()) store.handOffPushWake(schedule).result() else Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (fatal: Error) {
        throw fatal
    } catch (_: Exception) {
        PushWakeDiagnostics.event(PushWakeEvent.PersistenceFailed)
        Result.success()
    }

/**
 * Waits out a pending backoff in this request while it has a run left after this one. On its last run it hands the
 * episode's remaining attempts to a fresh request at once, instead of waiting out WorkManager's longer backoff before
 * the run cap would. A rejected enqueue retries past the cap.
 */
private fun retryOrHandOff(
    store: PushTokenStore,
    runAttemptCount: Int,
    schedule: () -> Boolean,
): Result =
    when {
        runAttemptCount < PUSH_WAKE_MAX_ATTEMPTS - 1 -> Result.retry()
        else -> store.handOffPushWake(schedule).result()
    }

/** Converts one attempt into a terminal result or backoff without growing a chain on failure. */
private suspend fun finishPushWakeWork(
    store: PushTokenStore,
    runAttemptCount: Int,
    recover: suspend () -> Unit,
    schedule: () -> Boolean,
    nowMs: () -> Long,
): Result {
    PushWakeDiagnostics.event(PushWakeEvent.WorkerStarted)
    recover()
    return when {
        !store.pushWakeCatchUpPending() -> Result.success()
        store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> parkSpentPushWake(store, schedule)
        store.pushWakeRetryDelay(nowMs()) > 0L -> retryOrHandOff(store, runAttemptCount, schedule)
        // A newer wake after success needs an immediate fresh successor, not an artificial debounce.
        else -> store.handOffPushWake(schedule).result()
    }
}

/**
 * Parks spent work for an external trigger. When an edge during the cooldown owes a reopen, hands it to one
 * successor timed for the cooldown's end instead, since this run is still inside it.
 */
private fun parkSpentPushWake(
    store: PushTokenStore,
    schedule: () -> Boolean,
): Result = if (store.pushWakeReopenRequested()) store.handOffPushWake(schedule).result() else Result.success()
