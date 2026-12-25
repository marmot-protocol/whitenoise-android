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
            await(waiter, waited = false)
        }

    /**
     * Runs [turn] for [request] when it gets the lane, and leaves the lane afterwards. The wait in line has its own
     * limit and never spends the decode's budget; a [wanted] request has no such limit. A [turn] returns true when
     * the worker ahead was still closing. A [wanted] request then goes back to its place in line for another turn,
     * and any other request gives up.
     */
    fun takeTurns(
        request: Any?,
        wanted: (() -> Boolean)?,
        turn: () -> Boolean,
    ) {
        var admitted = enter(MediaDecodePolicy.DEADLINE_MS, request, wanted)
        while (admitted == Turn.GRANTED) {
            var again: (() -> Boolean)? = null
            try {
                val workerAheadCloses = turn()
                again = wanted.takeIf { workerAheadCloses }
            } finally {
                if (again == null) leave()
            }
            admitted = again?.let { rejoin(request, it) } ?: return
        }
    }

    /**
     * Ends the turn of a holder that could not use it, and puts it back at its old place: before every other
     * [wanted] request, all of which arrived later, and after those with a time limit. It then waits like in [enter].
     */
    fun rejoin(
        request: Any?,
        wanted: () -> Boolean,
    ): Turn =
        lock.withLock {
            held = false
            val waiter = Waiter(request, deadline = 0L, wanted)
            line.addFirst(waiter)
            await(waiter, waited = true)
        }

    /** Waits, under the lock, until [waiter] gets its turn, is claimed or gives up. [waited] says if it did before. */
    private fun await(
        waiter: Waiter,
        waited: Boolean,
    ): Turn {
        changed.signalAll()
        var hasWaited = waited
        return try {
            while (!waiter.claimed && blocked(waiter) && !waiter.expired()) {
                hasWaited = true
                if (waiter.wanted != null) changed.await() else changed.awaitNanos(waiter.deadline - System.nanoTime())
            }
            when {
                waiter.claimed -> Turn.CLAIMED
                // A free lane is taken at once, but a caller that had to wait gets no turn after its deadline.
                blocked(waiter) || (hasWaited && waiter.expired()) -> Turn.EXPIRED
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
