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
import java.util.concurrent.atomic.AtomicBoolean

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

    /**
     * A waiter whose time ran out while the lane's lock was busy is still in line, yet is no longer offered. The
     * outer claim holds the lock past that waiter's deadline, and the claim made inside it sees the same line.
     */
    @Test
    fun aWaiterPastItsDeadlineIsNotClaimedBeforeItLeaves() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val late = queue("late", timeoutMs = SHORT_WAIT_MS, awaitInLine = true)
        val offeredLate = mutableListOf<Any>()

        lane.claimNext(0) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * SHORT_WAIT_MS)
            while (System.nanoTime() < deadline) Thread.yield()
            assertNull(lane.claimNext(0) { offeredLate.add(it) })
            false
        }

        assertTrue("A waiter out of time must not be offered", offeredLate.isEmpty())
        assertEquals(Turn.EXPIRED, late.await())
    }

    /**
     * A waiter whose time ran out gets no late turn, even when the lane is freed before its thread wakes. The
     * claim holds the lock past the waiter's deadline and ends the holder's turn before letting go of it.
     */
    @Test
    fun aWaiterPastItsDeadlineIsNotGrantedALateTurn() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val late = queue("late", timeoutMs = SHORT_WAIT_MS, awaitInLine = true)
        val next = queue(null)

        lane.claimNext(0) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2 * SHORT_WAIT_MS)
            while (System.nanoTime() < deadline) Thread.yield()
            lane.leave()
            false
        }

        assertEquals(Turn.EXPIRED, late.await())
        assertEquals("The freed lane goes to the request behind", Turn.GRANTED, next.await())
    }

    /** An interrupted waiter leaves the line, so the request behind it becomes the one admitted next. */
    @Test
    fun anInterruptedWaiterLeavesTheLine() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val interrupted = queue("interrupted")
        val match = queue("match")
        val offered = mutableListOf<Any>()

        threads[0].interrupt()
        threads[0].join(JOIN_MS)
        lane.claimNext(0) { offered.add(it) }

        assertTrue("The interrupted wait ends by throwing", interrupted.isDone)
        assertEquals(listOf<Any>("match"), offered)
        assertEquals(Turn.CLAIMED, match.await())
    }

    /** A tile on screen keeps its place however long the wait is, and gets its turn when the lane is freed. */
    @Test
    fun aWantedWaiterHasNoTimeLimit() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val tile = queueTile("tile") { true }
        Thread.sleep(SHORT_WAIT_MS)

        assertFalse("The tile stays in line", tile.isDone)
        lane.leave()
        assertEquals(Turn.GRANTED, tile.await())
    }

    /** Playback can run out of time and a tile cannot, so playback is admitted and offered first. */
    @Test
    fun aRequestWithATimeLimitGoesBeforeWaitingTiles() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val firstTile = queueTile("first tile") { true }
        val secondTile = queueTile("second tile") { true }
        val playback = queue("playback")
        val offered = mutableListOf<Any>()

        assertNull(
            lane.claimNext(0) {
                offered.add(it)
                false
            },
        )
        lane.leave()

        assertEquals(listOf<Any>("playback"), offered)
        assertEquals(Turn.GRANTED, playback.await())
        assertFalse(firstTile.isDone)
        lane.leave()
        assertEquals("Tiles keep their own order", Turn.GRANTED, firstTile.await())
        assertFalse(secondTile.isDone)
        lane.leave()
        assertEquals(Turn.GRANTED, secondTile.await())
    }

    /** A tile that left the screen is never offered, gets no turn, and lets the one behind it move up. */
    @Test
    fun aTileNobodyWantsAnymoreLeavesTheLine() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        val visible = AtomicBoolean(true)
        val gone = queueTile("gone") { visible.get() }
        val tile = queueTile("tile") { true }
        val offered = mutableListOf<Any>()

        visible.set(false)
        // The gone tile may leave the line by itself first, and then the one behind it is rightly offered.
        assertNull(
            lane.claimNext(0) {
                offered.add(it)
                false
            },
        )
        lane.leave()

        assertFalse("A tile that is gone must not be offered", "gone" in offered)
        assertEquals(Turn.EXPIRED, gone.await())
        assertEquals(Turn.GRANTED, tile.await())
    }

    /** A tile whose turn came too early keeps its place: after playback, and before a tile that arrived later. */
    @Test
    fun aTileThatRejoinsKeepsItsPlace() {
        assertEquals(Turn.GRANTED, lane.enter(0, "first") { true })
        val later = queueTile("later") { true }
        val playback = queue("playback")

        val first = startTile { lane.rejoin("first") { true } }

        assertEquals(Turn.GRANTED, playback.await())
        assertEquals("first", lane.claimNext(0) { true })
        assertEquals(Turn.CLAIMED, first.await())
        lane.leave()
        assertEquals(Turn.GRANTED, later.await())
    }

    /** A tile that left the screen during its turn gets no second one, even when the lane is free. */
    @Test
    fun aTileNobodyWantsAnymoreDoesNotRejoin() {
        assertEquals(Turn.GRANTED, lane.enter(0, "gone") { true })

        assertEquals(Turn.EXPIRED, lane.rejoin("gone") { false })
        assertEquals("The lane is free for the next caller", Turn.GRANTED, lane.enter(0))
    }

    /** With nobody in line the holder waits for the collection window, and takes a match that arrives within it. */
    @Test
    fun anArrivalWithinTheCollectionWindowIsOffered() {
        assertEquals(Turn.GRANTED, lane.enter(0))
        assertNull(lane.claimNext(1) { true })
        val claim = FutureTask { lane.claimNext(WAIT_MS) { it == "match" } }
        val holder = Thread(claim).also(threads::add)
        holder.start()
        awaitTimedWait(holder)

        // The waiting holder may claim the match before its thread is ever seen parked, so don't wait for that.
        val match = queue("match", awaitInLine = false)

        assertEquals("match", claim.get(WAIT_MS, TimeUnit.MILLISECONDS))
        assertEquals(Turn.CLAIMED, match.await())
    }

    /** Starts a caller and returns once it is waiting in line, so the next one arrives behind it. */
    private fun queue(
        request: Any?,
        timeoutMs: Long = WAIT_MS,
        awaitInLine: Boolean = timeoutMs == WAIT_MS,
    ): FutureTask<Turn> {
        val task = FutureTask { lane.enter(timeoutMs, request) }
        val thread = Thread(task).also(threads::add)
        thread.start()
        if (awaitInLine) awaitTimedWait(thread)
        return task
    }

    /** Starts a tile that waits while [wanted], and returns once it is in line. */
    private fun queueTile(
        request: Any?,
        wanted: () -> Boolean,
    ): FutureTask<Turn> = startTile { lane.enter(0, request, wanted) }

    /** Runs a tile's [wait] on its own thread, and returns once it is in line. */
    private fun startTile(wait: () -> Turn): FutureTask<Turn> {
        val task = FutureTask(wait)
        val thread = Thread(task).also(threads::add)
        thread.start()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (thread.state != Thread.State.WAITING) {
            check(System.nanoTime() < deadline) { "The tile never waited in line" }
            Thread.yield()
        }
        return task
    }

    /** Returns how the caller's wait ended, failing if it is still in line. */
    private fun FutureTask<Turn>.await(): Turn = get(WAIT_MS, TimeUnit.MILLISECONDS)

    private companion object {
        const val WAIT_MS = 10_000L
        const val SHORT_WAIT_MS = 200L
        const val JOIN_MS = 2_000L
    }
}
