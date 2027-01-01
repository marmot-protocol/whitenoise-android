package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Serializes query plus committed enqueue across all callback/lifecycle callers.
 * RUNNING includes the interval between doWork returning and its database completion.
 * A queued leaf reads the newest marker; otherwise append exactly one successor.
 * No worker returns failure: exhaustion is success with an unresolved durable marker.
 * A spent episode queues work only for the reopen that a wake, unlock or network return during its cooldown owes,
 * timed for the cooldown's end (#6391).
 */
internal object PushWakeRecoveryScheduler {
    internal const val WORK_NAME = "push-wake-recovery"
    private val lock = Any()

    /**
     * Confirms a durable queued owner, or reports failure while retaining the obligation. Call off main.
     * A worker passes its own [caller] id so its RUNNING state does not count as another attempt in flight.
     */
    fun schedule(
        context: Context,
        expedited: Boolean = false,
        caller: UUID? = null,
        nowMs: () -> Long = System::currentTimeMillis,
    ): Boolean =
        runCatching {
            // Resolved only once recovery is owed, so an idle check never initializes WorkManager.
            val workManager by lazy { WorkManager.getInstance(context) }
            var queued = emptyList<WorkInfo>()
            var behindCapped = false
            val store = PushTokenStore.create(context)
            schedule(
                store = store,
                states = {
                    val attempts = store.pushWakeAttempts()
                    val others = workManager.getWorkInfosForUniqueWork(WORK_NAME).get().filter { it.id != caller }
                    queued = others.filter { ownsPushWake(it, attempts) }
                    behindCapped = queued.size < others.size
                    queued.map { it.state }
                },
                nowMs = nowMs,
                advance = { queued.forEach { advanceDelayedPushWake(workManager, it) } },
                behindCapped = { behindCapped },
                enqueue = { delayMs ->
                    workManager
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

    /**
     * Injectable transaction boundary used by both real database integration and deterministic race tests.
     * When recovery is due now but a queued successor still waits out a backoff or cooldown that no longer applies,
     * [advance] pulls it forward instead of leaving every later wake behind it. [behindCapped] reports a request that
     * [states] left out because its runs left cannot cover the episode, which a new successor still waits behind.
     */
    internal fun schedule(
        store: PushTokenStore,
        states: () -> List<WorkInfo.State>,
        nowMs: () -> Long = System::currentTimeMillis,
        advance: () -> Unit = {},
        behindCapped: () -> Boolean = { false },
        enqueue: (Long) -> Unit,
    ): Boolean =
        synchronized(lock) {
            runCatching {
                if (!store.pushWakeRecoveryOwed()) return@synchronized true
                val current = states()
                val delayMs = pushWakeSuccessorDelayMs(store, current, nowMs(), behindCapped())
                when {
                    !hasQueuedPushWake(current) -> enqueue(delayMs)
                    delayMs == 0L -> advance()
                }
                PushWakeDiagnostics.event(PushWakeEvent.Scheduled)
            }.onFailure { PushWakeDiagnostics.event(PushWakeEvent.ScheduleFailed) }.isSuccess
        }
}

/**
 * A successor appended behind a running spent attempt or a request [behindCapped] at the run cap starts as soon as the
 * work ahead of it ends. A running final attempt's outcome alone decides whether a cooldown follows, and a success
 * must not leave a newer wake waiting out the cooldown it pre-set. A request [behindCapped] at the run cap exits
 * whenever WorkManager next runs it, and WorkManager counts an appended delay from that exit, so a stored delay would
 * restart the backoff or push the catch-up past the cooldown. A successor that starts before the delay ends queues or
 * retries for the time left. Any other successor waits out the stored backoff or cooldown.
 */
internal fun pushWakeSuccessorDelayMs(
    store: PushTokenStore,
    states: List<WorkInfo.State>,
    nowMs: Long,
    behindCapped: Boolean = false,
): Long =
    if (behindCapped || (WorkInfo.State.RUNNING in states && store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS)) {
        0L
    } else {
        store.pushWakeRetryDelay(nowMs)
    }

/**
 * A queued request owns a newer wake only while its runs left cover the episode's attempts left, that is, while it has
 * run no more often than the episode has spent [attempts], since a run past the worker's run cap makes no attempt and
 * only hands the episode on. One that already ran four times, left by a system stop during its fourth run or by an
 * older install, never does. Nor does one that retried more often, as after an edge reopened the episode once its
 * cooldown ended.
 */
private fun ownsPushWake(
    info: WorkInfo,
    attempts: Int,
): Boolean =
    when (info.state) {
        WorkInfo.State.ENQUEUED -> info.runAttemptCount < PUSH_WAKE_MAX_ATTEMPTS && info.runAttemptCount <= attempts
        else -> true
    }

/** A running or finishing worker cannot promise to observe a newer generation. */
internal fun hasQueuedPushWake(states: List<WorkInfo.State>): Boolean =
    states.any { state ->
        state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.BLOCKED
    }

/**
 * Rewrites a queued request that has not run yet to start without its initial delay. A retried request keeps
 * WorkManager's backoff, and running or blocked work is left alone.
 */
private fun advanceDelayedPushWake(
    workManager: WorkManager,
    info: WorkInfo,
) {
    if (info.state != WorkInfo.State.ENQUEUED || info.runAttemptCount > 0 || info.initialDelayMillis == 0L) return
    // Best effort: the queued request still owns the obligation if the rewrite loses a race with its start.
    runCatching { workManager.updateWork(pushWakeWorkRequest(false, Build.VERSION.SDK_INT, id = info.id)).get() }
}

/** Builds one connected-network request; quota rejection downgrades to regular work. */
internal fun pushWakeWorkRequest(
    expedited: Boolean,
    sdk: Int,
    delayMs: Long = 0L,
    id: UUID? = null,
): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<PushWakeRecoveryWorker>()
        .apply { if (id != null) setId(id) }
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, PUSH_WAKE_BACKOFF_MS, TimeUnit.MILLISECONDS)
        .apply {
            if (delayMs > 0L) {
                setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            } else if (mayExpeditePushWake(expedited, sdk)) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()
