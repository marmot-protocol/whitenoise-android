package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.SECOND_EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.SECOND_NOTE
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Coverage of a later page's event-card read at its edges (#2238). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class LaterPageWarmCoverageTest : EventCardLaterPageTestBase() {
    @After
    override fun tearDownEventCardScope() {
        super.tearDownEventCardScope()
        PerformanceDiagnostics.stop()
    }

    @Test
    fun olderPageWithManyCardsHasEveryCardRead() {
        manyCardsFixture(cacheRead = {}).use { fixture ->
            val advanced = fixture.pageOlder()
            fixture.awaitIdleCondition { advanced.value != null && fixture.composed.size >= MANY_CARDS }
            val states = fixture.composedCardStates()
            assertFalse("no card composes Loading", LOADING in states)
            assertEquals(MANY_CARDS, states.filter { it.startsWith(LOADED) }.toSet().size)
        }
    }

    @Test
    fun readCutShortKeepsItsParseAndItsNearestCards() {
        val later = CountDownLatch(1)
        val reads = AtomicInteger()
        manyCardsFixture { if (reads.incrementAndGet() > 1) later.await(NEVER_SECONDS, TimeUnit.SECONDS) }
            .useWithLatches(later) {
                val advanced = pageOlder()
                awaitIdleCondition { cacheReads.get() >= 2 }
                advanceMainLooperPast(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS)
                awaitIdleCondition { advanced.value != null && composed.size >= MANY_CARDS }
                assertEquals("each card message is parsed once", MANY_CARDS, cardParses.get())
                val nearest = (MANY_CARDS downTo MANY_CARDS - BATCH + 1).map { "$LOADED ${eventCardIdOf(it)}" }.toSet()
                assertEquals("the first batch is the page's newest cards", nearest, loadedComposedCardSet())
            }
    }

    @Test
    fun messageEditedDuringTheReadHasItsNewCardRead() {
        val newest = timelineRecord(NEWEST_ID, 2uL, plaintext = "plain newest")
        val edited = timelineRecord(EDITED_ID, 1uL, plaintext = "nostr:$NOTE")
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(edited, newest),
        ) { read ->
            val advanced = pageOlder()
            awaitIdleCondition { cacheReads.get() >= 1 }
            timelineScript.installedWindow =
                InstalledConversationWindow(
                    page = timelinePage(edited.copy(plaintext = "nostr:$SECOND_NOTE"), newest),
                    frame = MarmotWindowTestFakes.conversationFrame("Timeline group"),
                )
            read.countDown()
            awaitIdleCondition { advanced.value != null && composed.isNotEmpty() }
            assertEquals(listOf("$LOADED $SECOND_EVENT_ID"), distinctComposedCardStates())
        }
    }

    @Test
    fun droppedReadStillReportsItsBindingTime() {
        PerformanceDiagnostics.stop()
        assumeTrue(PerformanceDiagnostics.start().active)
        val newest = timelineRecord(NEWEST_ID, 2uL, plaintext = "plain newest")
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(timelineRecord(EDITED_ID, 1uL, plaintext = "nostr:$NOTE"), newest),
        ) { read ->
            val advanced = pageOlder()
            awaitIdleCondition { cacheReads.get() >= 1 }
            advanceMainLooperPast(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS)
            awaitIdleCondition { advanced.value != null }
            read.countDown()
            awaitIdleCondition { droppedWarmLines().isNotEmpty() }
            val match = DURATION.find(droppedWarmLines().single())
            val duration = match?.groupValues?.get(1)?.toLong()
            assertTrue("the dropped read reported duration_ms=$duration", (duration ?: 0L) > 0L)
        }
    }

    private fun manyCardsFixture(cacheRead: () -> Unit): EventCardConversationFixture {
        val cards = eventCardRows(1..MANY_CARDS)
        val newest = timelineRecord(NEWEST_ID, (MANY_CARDS + 1).toULong(), plaintext = "plain newest")
        return EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(*(cards + newest).toTypedArray()),
            cacheRead = cacheRead,
        )
    }

    private class PageResult {
        @Volatile var value: Boolean? = null
    }

    private fun EventCardConversationFixture.pageOlder(): PageResult {
        compose()
        awaitIdleCondition { controller.hasPreparedInitialPresentation && controller.timeline.isNotEmpty() }
        val result = PageResult()
        testScope.launch { result.value = controller.loadOlderTimelinePage() }
        return result
    }

    private fun droppedWarmLines(): List<String> =
        PerformanceDiagnostics.exportLines().filter { " phase=event_card_page_warm " in it && " result=dropped " in it }

    private companion object {
        val NEWEST_ID = "d1".repeat(32)
        val EDITED_ID = "e1".repeat(32)
        const val MANY_CARDS = 40
        const val BATCH = 16
        const val NEVER_SECONDS = 120L
        val DURATION = Regex(" duration_ms=(\\d+) ")
    }
}
