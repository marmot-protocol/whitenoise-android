package dev.ipf.whitenoise.android.widget

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationWidgetRefreshSignalsTest {
    /** Row bursts settle into one refresh, and only the first, privacy-changing signal blanks the rows. */
    @Test
    fun ordinaryRowBurstsRefreshOnceWithoutBlankingExistingRows() =
        runTest {
            val signals = MutableSharedFlow<WidgetRefreshSignal>()
            val requests = mutableListOf<Boolean>()
            backgroundScope.launch { collectWidgetRefreshes(signals, redact = {}) { requests.add(it) } }
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(0)))
            runCurrent()
            assertEquals(listOf(true), requests)
            for (row in 1..3) {
                signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(row)))
                runCurrent()
                advanceTimeBy(100)
            }
            assertEquals(listOf(true), requests)
            advanceTimeBy(150)
            runCurrent()
            assertEquals(listOf(true, false), requests)
        }

    /** A privacy change refreshes at once with blanking and drops a row refresh still waiting to settle. */
    @Test
    fun privacyChangeRedactsImmediatelyAndCancelsPendingContentRefresh() =
        runTest {
            val signals = MutableSharedFlow<WidgetRefreshSignal>()
            val requests = mutableListOf<Boolean>()
            backgroundScope.launch { collectWidgetRefreshes(signals, redact = {}) { requests.add(it) } }
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(0)))
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(1)))
            runCurrent()
            advanceTimeBy(100)
            signals.emit(WidgetRefreshSignal(listOf("account", true), listOf(1)))
            runCurrent()
            assertEquals(listOf(true, true), requests)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(listOf(true, true), requests)
        }

    /**
     * A privacy change blanks the widgets while an earlier row refresh is stuck in a read that cannot be cancelled,
     * instead of waiting for that read to return.
     */
    @Test
    fun privacyChangeBlanksBeforeAStuckRefreshReturns() =
        runTest {
            val signals = MutableSharedFlow<WidgetRefreshSignal>(extraBufferCapacity = 4)
            val stuckRead = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            backgroundScope.launch {
                collectWidgetRefreshes(signals, redact = { events += "redact" }) { redactFirst ->
                    events += "refresh($redactFirst)"
                    if (!redactFirst) withContext(NonCancellable) { stuckRead.await() }
                }
            }
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(0)))
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(1)))
            advanceTimeBy(300)
            runCurrent()
            val stuckAt = events.indexOf("refresh(false)")
            assertTrue("the row refresh is stuck in its read: $events", stuckAt >= 0)

            signals.emit(WidgetRefreshSignal(listOf("account", true), listOf(1)))
            runCurrent()
            val blanks = events.drop(stuckAt + 1)
            stuckRead.complete(Unit)
            runCurrent()
            assertTrue("the widgets blank while the read is stuck: $blanks", blanks.any { it != "refresh(false)" })
            assertEquals("refresh(true)", events.last())
        }

    /**
     * A privacy change still blanks the widgets when an ordinary row update arrived first and is itself waiting for
     * the stuck refresh to finish.
     */
    @Test
    fun privacyChangeBlanksWhileARowUpdateWaitsOnAStuckRefresh() =
        runTest {
            val signals = MutableSharedFlow<WidgetRefreshSignal>(extraBufferCapacity = 4)
            val stuckRead = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            backgroundScope.launch {
                collectWidgetRefreshes(signals, redact = { events += "redact" }) { redactFirst ->
                    events += "refresh($redactFirst)"
                    if (!redactFirst) withContext(NonCancellable) { stuckRead.await() }
                }
            }
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(0)))
            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(1)))
            advanceTimeBy(300)
            runCurrent()
            val stuckAt = events.indexOf("refresh(false)")
            assertTrue("the row refresh is stuck in its read: $events", stuckAt >= 0)

            signals.emit(WidgetRefreshSignal(listOf("account", false), listOf(2)))
            runCurrent()
            signals.emit(WidgetRefreshSignal(listOf("account", true), listOf(2)))
            runCurrent()
            val blanks = events.drop(stuckAt + 1)
            stuckRead.complete(Unit)
            advanceTimeBy(300)
            runCurrent()
            assertTrue("the widgets blank while the read is stuck: $blanks", "redact" in blanks)
        }
}
