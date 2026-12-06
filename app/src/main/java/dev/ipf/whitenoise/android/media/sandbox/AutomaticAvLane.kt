package dev.ipf.whitenoise.android.media.sandbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Admits one automatic operation at a time, strictly in arrival order. Every automatic request waits in this one
 * line, whatever it decodes and whether or not it may share a worker, so the request a holder may claim as its
 * partner is the same request admission would serve next.
 */
internal class AutomaticAvLane {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val line = ArrayDeque<Waiter>()
    private var held = false

    /**
     * Joins the back of the line and waits up to [timeoutMs] for a turn. A waiter that names its [request] can
     * instead be claimed by the holder, and then leaves the line without ever holding the lane.
     */
    fun enter(
        timeoutMs: Long,
        request: Any? = null,
    ): Turn {
        val started = System.nanoTime()
        return lock.withLock {
            val waiter = Waiter(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
            line.addLast(waiter)
            changed.signalAll()
            try {
                var waited = false
                while (!waiter.claimed && blocked(waiter) && !waiter.expired()) {
                    waited = true
                    changed.awaitNanos(waiter.deadline - System.nanoTime())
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
        }.also {
            qualificationWaits.get()?.add(System.nanoTime() - started)
        }
    }

    /** Populated by the instrumented request that owns this calling thread. */
    companion object {
        val qualificationWaits = ThreadLocal<MutableList<Long>>()
    }

    /** A waiter that is still in line moves only when the lane is free and nobody arrived before it. */
    private fun blocked(waiter: Waiter): Boolean = held || line.first() !== waiter

    /** Ends the holder's turn and admits whoever is first in line. */
    fun leave() =
        lock.withLock {
            held = false
            changed.signalAll()
        }

    /**
     * Offers the holder the request that would be admitted next, waiting up to [collectMs] for one to arrive when
     * the line is empty. [claim] runs under the lane's lock and returns whether it took the request, which then
     * leaves the line. A request further back is never offered, because taking it would serve it ahead of
     * everything that arrived before it. Nor is a waiter whose time in line has run out, even if its thread has
     * not yet woken to leave: it has given up, and a claim would start work nobody is waiting for.
     */
    fun claimNext(
        collectMs: Long,
        claim: (Any) -> Boolean,
    ): Any? =
        lock.withLock {
            var nanos = TimeUnit.MILLISECONDS.toNanos(collectMs)
            while (line.isEmpty() && nanos > 0L) nanos = changed.awaitNanos(nanos)
            val next = line.firstOrNull()?.takeUnless { it.expired() }
            val request = next?.request
            if (next == null || request == null || !claim(request)) {
                null
            } else {
                line.removeFirst()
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
    ) {
        var claimed = false

        /** Whether the wait this caller allowed itself has run out, on the monotonic clock. */
        fun expired(): Boolean = System.nanoTime() - deadline >= 0L
    }
}
