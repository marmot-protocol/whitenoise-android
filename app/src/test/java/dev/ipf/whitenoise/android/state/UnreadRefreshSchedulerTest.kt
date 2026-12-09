package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnreadRefreshSchedulerTest {
    /** A burst of schedule calls refreshes each non-blank account once, in first-seen order. */
    @Test
    fun aBurstRefreshesEachNonBlankAccountOnce() =
        runTest {
            val refreshes = mutableListOf<String>()
            val scheduler = scheduler { refreshes += it }
            scheduler.schedule("alice")
            scheduler.schedule("   ")
            scheduler.schedule("")
            scheduler.schedule("bob")
            repeat(20) { scheduler.schedule("alice") }
            scheduler.schedule("carol")
            scheduler.awaitIdle()
            assertEquals(listOf("alice", "bob", "carol"), refreshes)
        }

    /** Work scheduled while a refresh is in flight runs in a follow-on wave, never a parallel drain. */
    @Test
    fun accountsScheduledDuringDrainAreNotLost() {
        for (second in listOf("bob", "alice")) {
            runTest {
                val refreshes = mutableListOf<String>()
                val releaseFirst = CompletableDeferred<Unit>()
                val scheduler =
                    scheduler { ref ->
                        if (refreshes.isEmpty()) releaseFirst.await()
                        refreshes += ref
                    }
                scheduler.schedule("alice")
                advanceTimeBy(UnreadRefreshScheduler.DEFAULT_DRAIN_WINDOW_MILLIS + 1)
                scheduler.schedule(second)
                advanceTimeBy(1_000)
                assertTrue("a parallel drain started for $second", refreshes.isEmpty())
                releaseFirst.complete(Unit)
                scheduler.awaitIdle()
                assertEquals("$second was lost", listOf("alice", second), refreshes)
            }
        }
    }

    @Test
    fun cancelAndClearDropsPendingWorkBeforeItRefreshes() =
        runTest {
            val refreshes = mutableListOf<String>()
            val scheduler = scheduler { refreshes += it }
            scheduler.schedule("alice")
            runCurrent()
            scheduler.cancelAndClear()
            advanceUntilIdle()
            assertTrue(refreshes.isEmpty())
        }

    @Test
    fun cancelAndClearWaitsForActiveRefreshToCancel() =
        runTest {
            var refreshEntered = false
            var cleanupEntered = false
            var cancellationCleanedUp = false
            val cleanupReleased = CompletableDeferred<Unit>()
            val scheduler =
                scheduler {
                    refreshEntered = true
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (cancelled: CancellationException) {
                        withContext(NonCancellable) {
                            cleanupEntered = true
                            cleanupReleased.await()
                        }
                        cancellationCleanedUp = true
                        throw cancelled
                    }
                }
            scheduler.schedule("alice")
            advanceTimeBy(UnreadRefreshScheduler.DEFAULT_DRAIN_WINDOW_MILLIS + 1)
            assertTrue(refreshEntered)

            // The pending set is already empty, so only cancelling the active drain can stop this refresh.
            val teardown = async(start = CoroutineStart.UNDISPATCHED) { scheduler.cancelAndClear() }
            runCurrent()
            assertTrue(cleanupEntered)
            assertFalse("teardown returned while the active refresh was still cancelling", teardown.isCompleted)
            cleanupReleased.complete(Unit)
            teardown.await()
            assertTrue("active refresh was not cancelled before teardown returned", cancellationCleanedUp)
        }

    @Test
    fun newBurstAfterIdleStartsAnotherDrain() =
        runTest {
            val refreshes = mutableListOf<String>()
            val scheduler = scheduler { refreshes += it }
            scheduler.schedule("alice")
            scheduler.awaitIdle()
            scheduler.schedule("bob")
            scheduler.awaitIdle()
            assertEquals(listOf("alice", "bob"), refreshes)
        }

    private fun TestScope.scheduler(refresh: suspend (String) -> Unit) =
        UnreadRefreshScheduler(
            scope = backgroundScope,
            refresh = refresh,
        )
}
