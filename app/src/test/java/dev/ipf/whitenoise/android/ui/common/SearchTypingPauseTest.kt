package dev.ipf.whitenoise.android.ui.common

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.measureTime

/** The wait after a keystroke follows the time the field's reads take, and never exceeds the caller's longest. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchTypingPauseTest {
    /** The first letter does not wait, and neither does the first one after the field was cleared or closed. */
    @Test fun firstLetterDoesNotWait() =
        runTest {
            val pause = pause()
            assertEquals(0L, pause.millisBefore("a", LONGEST))
            assertEquals(LONGEST, pause.millisBefore("al", LONGEST))
            assertEquals(LONGEST, pause.millisBefore("", LONGEST))
            assertEquals(0L, pause.millisBefore("b", LONGEST))
            pause.forgetText()
            assertEquals(0L, pause.millisBefore("c", LONGEST))
        }

    /** A quick read shortens the wait to the floor, a slower one to its own time, a slow one to the longest wait. */
    @Test fun waitFollowsTheLastReadWithinItsBounds() =
        runTest {
            val pause = pause()
            for ((read, wait) in listOf(5L to 80L, 200L to 200L, 5_000L to LONGEST, 90L to 90L)) {
                pause.measure { delay(read) }
                pause.millisBefore("a", LONGEST)
                assertEquals(wait, pause.millisBefore("al", LONGEST))
            }
        }

    /** A field whose first letter settles late lets it wait again once reads are slow; other fields never do. */
    @Test fun firstLetterWaitsOnlyWhereItSettlesLateAndReadsAreSlow() =
        runTest {
            for ((read, wait) in listOf(LONGEST - 1 to 0L, LONGEST to LONGEST)) {
                val settlesLate = pause(settles = false)
                settlesLate.measure { delay(read) }
                assertEquals(wait, settlesLate.millisBefore("a", LONGEST))
                val settlesAtOnce = pause()
                settlesAtOnce.measure { delay(read) }
                assertEquals(0L, settlesAtOnce.millisBefore("a", LONGEST))
            }
        }

    /** A text settles when a fixed longest wait would have ended, counted from its keystroke and not from the call. */
    @Test fun aTextSettlesWhenAFixedWaitWouldHaveEnded() =
        runTest {
            for ((firstTextSettles, firstWait) in listOf(true to 0L, false to LONGEST)) {
                val pause = pause(firstTextSettles)
                pause.millisBefore("a", LONGEST)
                assertEquals(firstWait, settlingMillis(pause))
                pause.millisBefore("al", LONGEST)
                delay(100L)
                assertEquals(LONGEST - 100L, settlingMillis(pause))
            }
        }

    /** A read that was replaced or failed may have been stopped early, so it never makes the next wait shorter. */
    @Test fun unfinishedReadOnlyLengthensTheWait() =
        runTest {
            val pause = pause()
            pause.millisBefore("a", LONGEST)
            stopAfter(10L, pause)
            assertEquals("nothing finished yet", LONGEST, pause.millisBefore("al", LONGEST))
            pause.measure { delay(150L) }
            stopAfter(10L, pause)
            assertEquals(150L, pause.millisBefore("ali", LONGEST))
            assertTrue(runCatching { pause.measure { error("read failed") } }.isFailure)
            assertEquals(150L, pause.millisBefore("alic", LONGEST))
            stopAfter(250L, pause)
            assertEquals(250L, pause.millisBefore("alice", LONGEST))
        }

    /** A read that cannot be stopped is never overlapped, and a read replaced while it waits never starts. */
    @Test fun oneReadRunsAtATime() =
        runTest {
            val pause = pause()
            val started = mutableListOf<String>()
            val reads =
                listOf("a", "al", "ali").map { text ->
                    launch {
                        pause.measure {
                            started += text
                            withContext(NonCancellable) { delay(LONGEST) }
                        }
                    }
                }
            runCurrent()
            reads[0].cancel()
            reads[1].cancel()
            advanceTimeBy(LONGEST - 1)
            assertEquals(listOf("a"), started)
            advanceTimeBy(2)
            assertEquals(listOf("a", "ali"), started)
        }

    /** A text that queued behind a slow read chose its wait too early, so it waits as that read's time asks. */
    @Test fun aQueuedReadWaitsAsTheEndedReadAsks() =
        runTest {
            val pause = pause()
            pause.millisBefore("a", LONGEST)
            pause.measure { }
            val slow = launch { pause.measure { withContext(NonCancellable) { delay(LONGEST) } } }
            advanceTimeBy(200L)
            assertEquals("the slow read still runs", 80L, pause.millisBefore("al", LONGEST))
            slow.cancel()
            delay(80L)
            var started = false
            launch { pause.measure { started = true } }
            advanceTimeBy(LONGEST - 81)
            assertFalse("the slow read has ended and set a longer wait", started)
            advanceTimeBy(2)
            assertTrue(started)
        }

    /** A pause that reads the test's virtual time. */
    private fun TestScope.pause(settles: Boolean = true) = SearchTypingPause(testScheduler.timeSource, settles)

    /** How long [pause] still holds back further reads. */
    private suspend fun TestScope.settlingMillis(pause: SearchTypingPause): Long =
        testScheduler.timeSource.measureTime { pause.untilSettled() }.inWholeMilliseconds

    /** Starts a read that never ends and cancels it after [millis]. */
    private fun TestScope.stopAfter(
        millis: Long,
        pause: SearchTypingPause,
    ) {
        advanceTimeBy(LONGEST)
        val read = launch { pause.measure { awaitCancellation() } }
        advanceTimeBy(millis)
        read.cancel()
        runCurrent()
    }

    private companion object {
        const val LONGEST = 300L
    }
}
