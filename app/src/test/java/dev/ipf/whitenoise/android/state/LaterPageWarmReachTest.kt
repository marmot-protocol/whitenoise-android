package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.absoluteValue

/**
 * Which cards a later page's read reaches (#2238): cards a first page cut short by its budget left unread, and, after
 * a jump, the cards nearest the message jumped to first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class LaterPageWarmReachTest : EventCardLaterPageTestBase() {
    @Test
    fun cardsAFirstPageLeftUnreadAreReadByTheNextPage() {
        val stuck = CountDownLatch(1)
        val reads = AtomicInteger()
        val cards = eventCardRows(1..MANY_CARDS)
        val inView = cards.takeLast(BATCH).mapTo(HashSet()) { it.messageIdHex }
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(*cards.toTypedArray()).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(timelineRecord(OLDER_ID, 0uL, plaintext = "older"), *cards.toTypedArray()),
            // The first page's second batch never answers; every other read does.
            cacheRead = { if (reads.incrementAndGet() == 2) stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
        ).useWithLatches(stuck) {
            composesRow = { it in inView }
            compose()
            awaitIdleCondition { cacheReads.get() >= 2 }
            advanceMainLooperPast(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS)
            awaitIdleCondition { controller.hasPreparedInitialPresentation }
            var advanced: Boolean? = null
            testScope.launch { advanced = controller.loadOlderTimelinePage() }
            awaitIdleCondition { advanced != null }
            composesRow = { true }
            awaitIdleCondition { composed.size >= MANY_CARDS }
            val states = composedCardStates()
            assertFalse("a card the first page left unread composed Loading", LOADING in states)
            assertEquals(MANY_CARDS, states.toSet().size)
        }
    }

    @Test
    fun farJumpReadsTheCardsNearestItsTargetFirst() {
        val stuck = CountDownLatch(1)
        val reads = AtomicInteger()
        val cards = eventCardRows(1..MANY_CARDS)
        val target = cards.single { it.timelineAt == TARGET_AT }
        val window = timelinePage(*cards.toTypedArray())
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(timelineRecord(NEWEST_ID, NEWEST_AT, plaintext = "plain newest")),
            jumpOutcomes = mutableListOf(ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(window))),
            cacheRead = { if (reads.incrementAndGet() > 1) stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
        ).useWithLatches(stuck) {
            compose()
            awaitIdleCondition { controller.hasPreparedInitialPresentation }
            var landed: MessageAvailability? = null
            testScope.launch { landed = controller.loadMessageAvailability(target.messageIdHex) }
            awaitIdleCondition { cacheReads.get() >= 2 }
            advanceMainLooperPast(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS)
            awaitIdleCondition { landed != null && composed.size >= MANY_CARDS }
            val byDistance =
                compareBy<TimelineMessageRecordFfi> { (it.timelineAt.toLong() - TARGET_AT.toLong()).absoluteValue }
                    .thenByDescending { it.timelineAt }
            val nearest =
                cards
                    .sortedWith(byDistance)
                    .take(BATCH)
                    .mapTo(HashSet()) { "$LOADED ${eventCardIdOf(it.timelineAt.toInt())}" }
            assertEquals("the batch read is the one nearest the target", nearest, loadedComposedCardSet())
        }
    }

    private companion object {
        val OLDER_ID = "0f".repeat(32)
        val NEWEST_ID = "d1".repeat(32)
        const val MANY_CARDS = 40
        const val BATCH = 16
        const val TARGET_AT = 12uL
        const val NEWEST_AT = 100uL
        const val NEVER_SECONDS = 120L
    }
}
