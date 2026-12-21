package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.BroadcastFrameClock
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A pending search return survives a slow layout while the same reader still owns it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationSearchReturnLayoutTest {
    /** A slow publication can finish measuring after the ordinary jump timeout. */
    @Test
    fun ownedLayoutWaitCompletesAfterTheOrdinaryJumpDeadline() =
        runTest {
            val viewport = ConversationTimelineViewport(LazyListState())
            val publication = emptyList<TimelineMessage>()
            val clock = BroadcastFrameClock()
            val waiting = async(clock) { viewport.awaitTimelineLayoutWhile({ publication }) { true } }
            runCurrent()
            advanceTimeBy(800L)
            assertFalse(waiting.isCompleted)

            viewport.onTimelineMeasured(publication)
            clock.sendFrame(800_000_000L)
            assertTrue(waiting.await())
        }

    /** A late layout cannot restore a bookmark whose row or navigation intent is gone. */
    @Test
    fun retiringTheReturnStopsTheLayoutWait() =
        runTest {
            val viewport = ConversationTimelineViewport(LazyListState())
            val publication = emptyList<TimelineMessage>()
            val clock = BroadcastFrameClock()
            var stillWanted = true
            val waiting = async(clock) { viewport.awaitTimelineLayoutWhile({ publication }) { stillWanted } }
            runCurrent()
            stillWanted = false
            viewport.onTimelineMeasured(publication)
            clock.sendFrame(16_000_000L)
            assertFalse(waiting.await())
        }
}
