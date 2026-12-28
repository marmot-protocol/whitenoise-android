package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shortest time between two reads of one account's whole chat list when both follow changes in that account.
 * Without it, an account in a busy group is read again for every message.
 */
internal const val SHORTCUT_CHANGE_READ_GAP_MS = 10_000L

/** Decides when each quick-switch account's dropped chat list is read again. Everything here is in memory only. */
internal class ShortcutRefillQueue(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lock = Any()

    /** When each account with a waiting refill is due; a refill leaves this map just before its read. */
    private val dueMs = LinkedHashMap<String, Long>()
    private val lastReadMs = HashMap<String, Long>()
    private var worker: Job? = null

    /** Ends the worker's current wait so that it looks at [dueMs] again. */
    private var workerWake: CompletableDeferred<Unit>? = null

    /**
     * Starts [accountRef]'s gap: a read of its whole chat list begins now, whether or not the result is kept. The read
     * covers every change so far, so a refill requested while it waited for its turn is dropped. Returns whether one
     * was, because a read that keeps nothing then has to request it again.
     */
    fun noteRead(accountRef: String): Boolean =
        synchronized(lock) {
            lastReadMs[accountRef] = nowMs()
            dueMs.remove(accountRef) != null
        }

    /**
     * How long a refill for a change in [accountRef] waits: [idleDelayMs], or longer while the account's last read
     * is under [SHORTCUT_CHANGE_READ_GAP_MS] old.
     */
    fun delayAfterChange(
        accountRef: String,
        idleDelayMs: Long,
    ): Long =
        synchronized(lock) {
            val gapLeftMs = lastReadMs[accountRef]?.let { it + SHORTCUT_CHANGE_READ_GAP_MS - nowMs() } ?: 0L
            maxOf(idleDelayMs, gapLeftMs)
        }

    /**
     * Requests [refill] for [accountRef] after [delayMs]. Requests share the earliest deadline, so steady traffic
     * cannot postpone a refill and a short request shortens a longer wait. A request made during the account's own
     * read keeps one follow-up.
     */
    fun request(
        scope: CoroutineScope,
        accountRef: String,
        delayMs: Long,
        refill: suspend (String) -> Unit,
    ) {
        var wake: CompletableDeferred<Unit>? = null
        var started: Job? = null
        synchronized(lock) {
            val requestedMs = nowMs() + delayMs
            dueMs[accountRef] = minOf(dueMs[accountRef] ?: requestedMs, requestedMs)
            if (worker == null) {
                started = scope.launch(start = CoroutineStart.LAZY) { runRefills(coroutineContext.job, refill) }
                worker = started
            } else {
                wake = workerWake
            }
        }
        wake?.complete(Unit)
        started?.let { job ->
            job.invokeOnCompletion { synchronized(lock) { if (worker === job) worker = null } }
            job.start()
        }
    }

    /** Runs due refills one at a time, earliest first, until none is left or [clear] retires [job]. */
    private suspend fun runRefills(
        job: Job,
        refill: suspend (String) -> Unit,
    ) {
        while (true) {
            var waitMs = 0L
            val wake = CompletableDeferred<Unit>()
            val accountRef =
                synchronized(lock) {
                    val next = dueMs.minByOrNull { it.value }?.takeIf { worker === job }
                    if (next == null) {
                        if (worker === job) worker = null
                        return
                    }
                    waitMs = next.value - nowMs()
                    // Set with the deadline it covers, so a sooner request cannot arrive unnoticed in between.
                    workerWake = wake
                    next.key.also { if (waitMs <= 0L) dueMs.remove(it) }
                }
            if (waitMs > 0L) withTimeoutOrNull(waitMs) { wake.await() } else refill(accountRef)
        }
    }

    /** Drops the waiting refills and read times of accounts that are not in [eligibleAccounts]. */
    fun retainOnly(eligibleAccounts: Set<String>) {
        synchronized(lock) {
            dueMs.keys.retainAll(eligibleAccounts)
            lastReadMs.keys.retainAll(eligibleAccounts)
        }
    }

    /** Cancels every waiting refill and forgets earlier read times. */
    fun clear() {
        val workerToCancel =
            synchronized(lock) {
                dueMs.clear()
                lastReadMs.clear()
                worker.also { worker = null }
            }
        workerToCancel?.cancel()
    }
}
