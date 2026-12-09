package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class StalenessGuardTest {
    /** Keeps a capture current until an explicit invalidation boundary advances. */
    @Test
    fun unchangedGuardKeepsCaptureCurrent() {
        val guard = StalenessGuard()

        assertTrue(guard.isCurrent(guard.capture()))
    }

    /** Makes every prior capture stale while returning the new current token. */
    @Test
    fun advanceInvalidatesEveryEarlierCapture() {
        val guard = StalenessGuard()
        val original = guard.capture()
        val first = guard.advance()
        val second = guard.advance()

        assertFalse(guard.isCurrent(original))
        assertFalse(guard.isCurrent(first))
        assertTrue(guard.isCurrent(second))
    }

    /** Accepts current publication and rejects a completion superseded while suspended. */
    @Test
    fun runIfCurrentPublishesOnlyTheNewestCompletion() {
        val guard = StalenessGuard()
        val stale = guard.capture()
        val current = guard.advance()
        val publications = mutableListOf<String>()

        assertFalse(guard.runIfCurrent(stale) { publications += "stale" })
        assertTrue(guard.runIfCurrent(current) { publications += "current" })
        assertEquals(listOf("current"), publications)
    }

    /** Compare-and-advance accepts one owner and rejects its superseded token. */
    @Test
    fun advanceIfCurrentIsAtomic() {
        val guard = StalenessGuard()
        val captured = guard.capture()

        assertEquals(1L, guard.advanceIfCurrent(captured))
        assertNull(guard.advanceIfCurrent(captured))
    }

    /** Serializes invalidation behind an already accepted publication block. */
    @Test
    fun advanceCannotInterleaveWithAcceptedPublication() {
        val guard = StalenessGuard()
        val captured = guard.capture()
        lateinit var advancer: Thread
        val accepted =
            guard.runIfCurrent(captured) {
                advancer = thread { guard.advance() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BLOCK_DEADLINE_SECONDS)
                while (advancer.state != Thread.State.BLOCKED) {
                    assertTrue(
                        "advance() never blocked behind the accepted publication (state ${advancer.state})",
                        advancer.state != Thread.State.TERMINATED && System.nanoTime() < deadline,
                    )
                    Thread.onSpinWait()
                }
                assertTrue("advance ran inside an accepted publication", guard.isCurrent(captured))
            }
        advancer.join()
        assertTrue(accepted)
        assertFalse(guard.isCurrent(captured))
    }

    /** Does not expose a new current token until its invalidation block is complete. */
    @Test
    fun advancePublishesItsTokenAfterInvalidation() {
        val guard = StalenessGuard()
        val original = guard.capture()
        val advanced = guard.advance { assertEquals(original, guard.capture()) }
        assertEquals(original + 1L, advanced)
        assertEquals(advanced, guard.capture())
    }

    /** Allocates a unique monotonically increasing token under concurrent invalidation. */
    @Test
    fun concurrentAdvanceDoesNotLoseInvalidations() {
        val guard = StalenessGuard()
        val workers = 8
        val advancesPerWorker = 250
        val tokens = Collections.synchronizedSet(mutableSetOf<Long>())
        List(workers) { thread { repeat(advancesPerWorker) { tokens += guard.advance() } } }.forEach { it.join() }

        assertEquals(workers * advancesPerWorker, tokens.size)
        assertEquals((workers * advancesPerWorker).toLong(), guard.capture())
    }

    private companion object {
        const val BLOCK_DEADLINE_SECONDS = 10L
    }
}
