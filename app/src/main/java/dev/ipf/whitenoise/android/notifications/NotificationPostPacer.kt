package dev.ipf.whitenoise.android.notifications

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * Keeps notification writes under Android's per-app notification rate limit.
 *
 * NotificationManagerService silently sheds an update of a card that is already posted while the package is above
 * five accepted posts and updates per second, which leaves the old card content on screen. Bursts of live updates
 * for one busy conversation reached eight to eleven calls per second in the field. This is a token bucket: a short
 * burst passes untouched, and beyond it every update waits for the next token instead of being dropped. A
 * superseded write is still skipped afterwards by the card's own generation checks, so waiting never changes what
 * ends up on screen, only when.
 *
 * Android never sheds a card's first post for its rate, but counts it, so [recordUnpaced] takes a token without
 * waiting. It neither sheds nor counts a cancel; group dismissals wait for a slot only to stay in step with the
 * summary writes.
 */
class NotificationPostPacer(
    private val refillIntervalMillis: Long = REFILL_INTERVAL_MILLIS,
    private val burstCapacity: Int = BURST_CAPACITY,
    private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private class TurnWaiter {
        val signal = CompletableDeferred<Unit>()
        var granted = false
    }

    private val turnLock = Any()
    private var turnHeld = false
    private val turnWaiters = ArrayDeque<TurnWaiter>()
    private val mutex = Mutex()
    private var tokens = burstCapacity.toDouble()
    private var lastRefillAtMillis = Long.MIN_VALUE

    @Volatile
    private var unpacedForTests = false

    /**
     * Takes one write token, waiting for the bucket to refill when a burst has used them up; returns the wait.
     * Waiting writes go in turn, and each looks again after its wait: first cards posted meanwhile count toward
     * Android's rate, so a write that ignored them could be shed.
     */
    suspend fun awaitSlot(): Long {
        acquireTurn()
        try {
            var waited = 0L
            var wait = takeTokenOrWait()
            while (wait > 0L) {
                sleep(wait)
                waited += wait
                wait = takeTokenOrWait()
            }
            return waited
        } finally {
            releaseTurn()
        }
    }

    /**
     * Takes one write token if one becomes available within [maxWaitMillis], covering both waiting for a turn and
     * token refill. Returns false when contention or unpaced writes exceed the budget so bounded sweep cleanup can
     * fall back and continue instead of stalling.
     */
    suspend fun awaitSlotWithin(maxWaitMillis: Long): Boolean {
        val deadline = nowMillis() + maxWaitMillis.coerceAtLeast(0L)
        if (!acquireTurnWithin(deadline)) return false
        try {
            var wait = takeTokenOrWait()
            while (wait > 0L) {
                val remaining = deadline - nowMillis()
                if (remaining <= 0L) return false
                sleep(minOf(wait, remaining))
                wait = takeTokenOrWait()
            }
            return true
        } finally {
            releaseTurn()
        }
    }

    /** Enters the FIFO turn queue unconditionally, cleaning up cleanly if cancelled while waiting. */
    private suspend fun acquireTurn() {
        val waiter =
            synchronized(turnLock) {
                if (!turnHeld) {
                    turnHeld = true
                    null
                } else {
                    TurnWaiter().also(turnWaiters::addLast)
                }
            } ?: return
        var completed = false
        try {
            waiter.signal.await()
            completed = true
        } finally {
            if (!completed) cancelTurnWaiter(waiter)
        }
    }

    /** Enters the FIFO turn queue only while time remains before [deadline]. */
    private suspend fun acquireTurnWithin(deadline: Long): Boolean {
        val waiter =
            synchronized(turnLock) {
                if (!turnHeld) {
                    turnHeld = true
                    return true
                }
                if (deadline - nowMillis() <= 0L) return false
                TurnWaiter().also(turnWaiters::addLast)
            }
        var returned = false
        try {
            val granted =
                coroutineScope {
                    val timer =
                        launch {
                            while (true) {
                                val remaining = deadline - nowMillis()
                                if (remaining <= 0L) {
                                    synchronized(turnLock) { waiter.signal.complete(Unit) }
                                    return@launch
                                }
                                sleep(remaining)
                            }
                        }
                    try {
                        waiter.signal.await()
                        synchronized(turnLock) { waiter.granted }
                    } finally {
                        timer.cancel()
                    }
                }
            returned = granted
            return granted
        } finally {
            if (!returned) cancelTurnWaiter(waiter)
        }
    }

    /** Removes a cancelled or timed-out waiter, or hands the turn on if it was already granted. */
    private fun cancelTurnWaiter(waiter: TurnWaiter) {
        val handedOver =
            synchronized(turnLock) {
                if (turnWaiters.remove(waiter)) false else waiter.granted
            }
        if (handedOver) releaseTurn()
    }

    /** Hands the turn to the next live waiter, or marks the pacer idle when none remain. */
    private fun releaseTurn() {
        val next =
            synchronized(turnLock) {
                var chosen: TurnWaiter? = null
                while (turnWaiters.isNotEmpty() && chosen == null) {
                    val candidate = turnWaiters.removeFirst()
                    if (!candidate.signal.isCompleted) {
                        candidate.granted = true
                        chosen = candidate
                    }
                }
                if (chosen == null) turnHeld = false
                chosen
            }
        next?.signal?.complete(Unit)
    }

    /**
     * Counts a write Android accepts at any rate, without waiting. The debt stops at [MAX_UNPACED_DEBT], so however
     * many first cards arrive together, the next update waits at most five refill intervals after the last one.
     */
    suspend fun recordUnpaced() {
        mutex.withLock {
            refill(nowMillis())
            tokens = (tokens - 1.0).coerceAtLeast(-MAX_UNPACED_DEBT)
        }
    }

    /** Takes a token and returns zero, or returns how long until one is due. */
    private suspend fun takeTokenOrWait(): Long =
        mutex.withLock {
            if (unpacedForTests) return@withLock 0L
            refill(nowMillis())
            if (tokens >= 1.0) {
                tokens -= 1.0
                0L
            } else {
                ceil((1.0 - tokens) * refillIntervalMillis).toLong().coerceAtLeast(1L)
            }
        }

    /**
     * Lets every write through at once while a test fixture owns [shared], and restores a full burst either way, so
     * no test waits real time on writes it does not count. NotificationPostPacerTest covers pacing itself.
     */
    @VisibleForTesting
    internal suspend fun setUnpacedForTests(unpaced: Boolean) {
        // A cancelled fixture still restores pacing from its finally block.
        withContext(NonCancellable) {
            mutex.withLock {
                unpacedForTests = unpaced
                tokens = burstCapacity.toDouble()
                lastRefillAtMillis = Long.MIN_VALUE
            }
        }
    }

    /** Adds the tokens earned since the last look, up to the burst capacity. */
    private fun refill(now: Long) {
        if (lastRefillAtMillis == Long.MIN_VALUE) lastRefillAtMillis = now
        val elapsed = (now - lastRefillAtMillis).coerceAtLeast(0L)
        if (elapsed <= 0L) return
        tokens = minOf(burstCapacity.toDouble(), tokens + elapsed.toDouble() / refillIntervalMillis)
        lastRefillAtMillis = now
    }

    companion object {
        /** Five writes per second is the platform cap; one token every 220 ms keeps a margin under it. */
        const val REFILL_INTERVAL_MILLIS = 220L

        /** Writes that may go out back to back before pacing starts; the platform tolerates a short burst. */
        const val BURST_CAPACITY = 4

        /**
         * Tokens first cards may owe. Android's rate estimate needs up to one second of quiet after an unlimited
         * burst before it accepts an update; repaying four tokens and earning one takes 1.1 seconds.
         */
        private const val MAX_UNPACED_DEBT = 4.0
        private const val NANOS_PER_MILLI = 1_000_000L

        /** The process-wide pacer every presenter shares, because the platform limit is per package. */
        val shared = NotificationPostPacer()
    }
}
