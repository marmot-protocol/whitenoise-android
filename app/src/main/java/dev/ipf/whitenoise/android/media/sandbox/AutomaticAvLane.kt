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
    ): Turn =
        lock.withLock {
            val waiter = Waiter(request)
            line.addLast(waiter)
            changed.signalAll()
            try {
                var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (!waiter.claimed && blocked(waiter) && nanos > 0L) nanos = changed.awaitNanos(nanos)
                when {
                    waiter.claimed -> Turn.CLAIMED
                    blocked(waiter) -> Turn.EXPIRED
                    else -> Turn.GRANTED.also { held = true }
                }
            } finally {
                // Leaving for any reason, an interrupt included, moves the line up.
                line.remove(waiter)
                changed.signalAll()
            }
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
     * everything that arrived before it.
     */
    fun claimNext(
        collectMs: Long,
        claim: (Any) -> Boolean,
    ): Any? =
        lock.withLock {
            var nanos = TimeUnit.MILLISECONDS.toNanos(collectMs)
            while (line.isEmpty() && nanos > 0L) nanos = changed.awaitNanos(nanos)
            val next = line.firstOrNull()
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
    ) {
        var claimed = false
    }
}
