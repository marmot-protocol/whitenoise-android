package dev.ipf.whitenoise.android.media.sandbox

import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvLane.Turn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** The one arrival order that automatic admission and pairing both follow. */
class AutomaticAvLaneTest {
    private val lane = AutomaticAvLane()
    private val threads = mutableListOf<Thread>()

    /** Stops any caller a failed assertion left waiting in line. */
    @After
    fun stopWaiters() {
        threads.forEach { it.interrupt() }
        threads.forEach { it.join(JOIN_MS) }
    }

    /** A matching request behind an unnamed one keeps its place, so the unnamed one is not made to wait for it. */
    @Test
    fun aMatchBehindAnotherRequestIsNotClaimed() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val ordinary = queue(null)
        val match = queue("match")
        val offered = mutableListOf<Any>()

        assertNull(lane.claimNext(0) { offered.add(it) })

        assertTrue("Nothing behind the head of the line may be offered", offered.isEmpty())
        lane.leave()
        assertEquals(Turn.GRANTED, ordinary.await())
        assertFalse("The match still waits for its own turn", match.isDone)
        lane.leave()
        assertEquals(Turn.GRANTED, match.await())
    }

    /** A request the holder declines stays first in line, and nothing behind it is offered instead. */
    @Test
    fun aDeclinedRequestIsNotSkipped() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val other = queue("other")
        val match = queue("match")
        val offered = mutableListOf<Any>()

        assertNull(
            lane.claimNext(0) {
                offered.add(it)
                it == "match"
            },
        )

        assertEquals(listOf<Any>("other"), offered)
        lane.leave()
        assertEquals(Turn.GRANTED, other.await())
        lane.leave()
        assertEquals(Turn.GRANTED, match.await())
    }

    /** The request admitted next can be claimed. It leaves the line at once and the one behind it moves up. */
    @Test
    fun theNextRequestIsClaimedWithoutTakingATurn() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val match = queue("match")
        val ordinary = queue(null)

        assertEquals("match", lane.claimNext(0) { it == "match" })

        assertEquals(Turn.CLAIMED, match.await())
        assertFalse("The lane is still held, so the request behind keeps waiting", ordinary.isDone)
        lane.leave()
        assertEquals(Turn.GRANTED, ordinary.await())
    }

    /** A caller that gives up leaves the line, so it can no longer be claimed and the next one is offered. */
    @Test
    fun aCallerThatGaveUpIsNotOffered() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val impatient = queue("impatient", timeoutMs = 1)
        assertEquals(Turn.EXPIRED, impatient.await())
        val match = queue("match")
        val offered = mutableListOf<Any>()

        lane.claimNext(0) { offered.add(it) }

        assertEquals(listOf<Any>("match"), offered)
        assertEquals(Turn.CLAIMED, match.await())
    }

    /** With nobody in line the holder waits for the collection window, and takes a match that arrives within it. */
    @Test
    fun anArrivalWithinTheCollectionWindowIsOffered() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        assertNull(lane.claimNext(1) { true })
        val claim = FutureTask { lane.claimNext(WAIT_MS) { it == "match" } }
        val holder = Thread(claim).also(threads::add)
        holder.start()
        awaitWaiting(holder)

        val match = queue("match")

        assertEquals("match", claim.get(WAIT_MS, TimeUnit.MILLISECONDS))
        assertEquals(Turn.CLAIMED, match.await())
    }

    /** Starts a caller and returns once it is waiting in line, so the next one arrives behind it. */
    private fun queue(
        request: Any?,
        timeoutMs: Long = WAIT_MS,
    ): FutureTask<Turn> {
        val task = FutureTask { lane.enter(timeoutMs, request) }
        val thread = Thread(task).also(threads::add)
        thread.start()
        if (timeoutMs == WAIT_MS) awaitWaiting(thread)
        return task
    }

    /** Waits until the thread is parked in a timed wait, which in these tests only the lane causes. */
    private fun awaitWaiting(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (thread.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < deadline) { "The caller never reached the lane" }
            Thread.yield()
        }
    }

    /** Returns how the caller's wait ended, failing if it is still in line. */
    private fun FutureTask<Turn>.await(): Turn = get(WAIT_MS, TimeUnit.MILLISECONDS)

    private companion object {
        const val WAIT_MS = 10_000L
        const val JOIN_MS = 2_000L
    }
}
