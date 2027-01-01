package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import androidx.work.ListenableWorker.Result

/**
 * Counts the enqueues push-wake workers have made for the pending episode since its last settled native attempt, its
 * start or reopen, or the last external wake, unlock or network return. Every worker enqueue spends one, including one
 * WorkManager rejects, so the count bounds worker scheduling apart from the four native attempts (#6391).
 */
internal const val KEY_WAKE_HANDOFFS = "push_wake_handoffs"

/**
 * Worker enqueues allowed between two refills. Refills come only from a settled attempt (at most four per episode), the
 * episode's end or reopen, or an external edge, so the workers of one episode enqueue a bounded number of times.
 */
internal const val PUSH_WAKE_MAX_HANDOFFS = 4

/** Worker enqueues spent since the last refill. */
internal fun PushTokenStore.pushWakeHandOffs(): Int =
    synchronized(PushTokenStore.LOCK) {
        preferences.getInt(KEY_WAKE_HANDOFFS, 0)
    }

/** What one worker hand-off achieved. */
internal enum class PushWakeHandOff {
    /** A request owns the episode, or nothing is owed. */
    Queued,

    /** WorkManager rejected the enqueue, and this request may retry it without native work. */
    Rejected,

    /** The budget is spent or could not be spent, and the pending episode waits for an external edge. */
    Spent,
}

/**
 * Spends one hand-off, then asks [schedule] for a request that owns the episode. Every enqueue a worker makes goes
 * through here. Once the budget is spent it logs that and enqueues nothing, and the episode stays pending: the next
 * wake schedules it, and the next unlock or network return does too, since it finds the budget spent.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.handOffPushWake(schedule: () -> Boolean): PushWakeHandOff {
    val spent =
        synchronized(PushTokenStore.LOCK) {
            val used = pushWakeHandOffs()
            when {
                used >= PUSH_WAKE_MAX_HANDOFFS -> PushWakeEvent.HandOffsSpent
                !preferences.edit().putInt(KEY_WAKE_HANDOFFS, used + 1).commit() ->
                    PushWakeEvent.PersistenceFailed
                else -> null
            }
        }
    return when {
        spent != null -> {
            PushWakeDiagnostics.event(spent)
            PushWakeHandOff.Spent
        }
        schedule() -> PushWakeHandOff.Queued
        else -> PushWakeHandOff.Rejected
    }
}

/** Ends the run unless WorkManager rejected the enqueue, which this request retries as a scheduling-only run. */
internal fun PushWakeHandOff.result(): Result =
    when (this) {
        PushWakeHandOff.Rejected -> Result.retry()
        else -> Result.success()
    }
