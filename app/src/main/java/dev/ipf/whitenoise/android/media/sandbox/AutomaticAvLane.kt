package dev.ipf.whitenoise.android.media.sandbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Admits one automatic operation at a time. Every automatic request waits in this one line, whatever it decodes and
 * whether or not it may share a worker, so the request a holder may claim as its partner is the same request
 * admission would serve next.
 *
 * Requests with a time limit are served before those that wait for as long as they are wanted, because only they can
 * run out of time. Within each group the order is strictly by arrival.
 */
internal class AutomaticAvLane {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val line = ArrayDeque<Waiter>()
    private var held = false

    /**
     * Joins the line and waits up to [timeoutMs] for a turn. With [wanted], the wait has no time limit and lasts
     * until that check says no. It is asked again whenever the line moves, under the lane's lock, so it must be
     * quick. A waiter that names its [request] can instead be claimed by the holder, and then leaves the line
     * without ever holding the lane.
     */
    fun enter(
        timeoutMs: Long,
        request: Any? = null,
        wanted: (() -> Boolean)? = null,
    ): Turn =
        lock.withLock {
            val waiter = Waiter(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), wanted)
            line.addLast(waiter)
            changed.signalAll()
            try {
                var waited = false
                while (!waiter.claimed && blocked(waiter) && !waiter.expired()) {
                    waited = true
                    if (wanted != null) changed.await() else changed.awaitNanos(waiter.deadline - System.nanoTime())
                }
                when {
                    waiter.claimed -> Turn.CLAIMED
                    // A free lane is taken at once, but a caller that had to wait gets no turn after its deadline.
                    blocked(waiter) || (waited && waiter.expired()) -> Turn.EXPIRED
                    else -> Turn.GRANTED.also { held = true }
                }
            } finally {
                // Leaving for any reason, an interrupt included, moves the line up.
                line.remove(waiter)
                changed.signalAll()
            }
        }

    /** A waiter that is still in line moves only when the lane is free and nobody goes before it. */
    private fun blocked(waiter: Waiter): Boolean = held || next() !== waiter

    /** The waiter admission serves next: the first one with a time limit, or else the first one of all. */
    private fun next(): Waiter? = line.firstOrNull { it.wanted == null } ?: line.firstOrNull()

    /** Ends the holder's turn and admits whoever is next. */
    fun leave() =
        lock.withLock {
            held = false
            changed.signalAll()
        }

    /**
     * Offers the holder the request that would be admitted next, waiting up to [collectMs] for one to arrive when
     * the line is empty. [claim] runs under the lane's lock and returns whether it took the request, which then
     * leaves the line. A request further back is never offered, because taking it would serve it ahead of
     * everything that goes before it. Nor is a waiter whose wait is over, even if its thread has not yet woken to
     * leave: it has given up, and a claim would start work nobody is waiting for.
     */
    fun claimNext(
        collectMs: Long,
        claim: (Any) -> Boolean,
    ): Any? =
        lock.withLock {
            var nanos = TimeUnit.MILLISECONDS.toNanos(collectMs)
            while (line.isEmpty() && nanos > 0L) nanos = changed.awaitNanos(nanos)
            val next = next()?.takeUnless { it.expired() }
            val request = next?.request
            if (next == null || request == null || !claim(request)) {
                null
            } else {
                line.remove(next)
                next.claimed = true
                changed.signalAll()
                request
            }
        }

    /** How a wait in line ended. */
    enum class Turn { GRANTED, CLAIMED, EXPIRED }

    private class Waiter(
        val request: Any?,
        val deadline: Long,
        val wanted: (() -> Boolean)?,
    ) {
        var claimed = false

        /** Whether this caller's wait is over: nobody wants the result, or its time on the monotonic clock ran out. */
        fun expired(): Boolean = if (wanted != null) !wanted.invoke() else System.nanoTime() - deadline >= 0L
    }
}
