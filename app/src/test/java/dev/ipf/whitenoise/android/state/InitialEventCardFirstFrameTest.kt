package dev.ipf.whitenoise.android.state

import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import dev.ipf.whitenoise.android.ui.conversation.nostr.noteBech32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The receipt loop retries a failed open while the listener runs and contains every receipt failure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class InitialEventCardFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A cold cache read settling just before the card budget (past the profile budget) composes Loaded at first. */
    @Test
    fun slowColdCacheReadComposesTheCardLoadedOnItsFirstFrame() {
        val startedAtMs = SystemClock.uptimeMillis()
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val fixture =
            cardConversation(
                cacheRead = {
                    readEntered.countDown()
                    releaseRead.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS)
                },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition {
                fixture.controller.isHoldingInitialPageForEventCards && readEntered.count == 0L
            }
            val remainingBeforeBudget =
                startedAtMs + INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS - 1L - SystemClock.uptimeMillis()
            assertTrue("budget must not expire before the test advances virtual time", remainingBeforeBudget > 0L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(remainingBeforeBudget))
            assertTrue(
                "page must stay held right before the card budget",
                fixture.controller.isHoldingInitialPageForEventCards,
            )
            assertFalse(fixture.controller.hasPublishedAuthoritativeTimeline)
            assertTrue("nothing composes while the page is held", fixture.composed.isEmpty())
            releaseRead.countDown()
            fixture.awaitIdleCondition(fixture::openedWithACard)
            assertTrue("the read settled the hold, not the budget", fixture.cacheReads.get() >= 1)
            assertTrue("the held page published with readiness", fixture.controller.hasPublishedAuthoritativeTimeline)
            assertEquals(
                "no Loading card may compose before the cached card",
                listOf("$LOADED $EVENT_ID"),
                fixture.composed.map(::describe).distinct(),
            )
        } finally {
            releaseRead.countDown()
            fixture.close()
        }
    }

    /** A first page naming 40 cards holds only viewport rows on frame 0 and warms all 40 without a 32-card cap. */
    @Test
    fun firstPageWithManyCardsHasEveryCardRead() {
        val cards =
            (1..MANY_CARDS).map { index ->
                val eventId = index.toString(16).padStart(64, '0')
                timelineRecord(index.toString(16).padStart(64, 'c'), index.toULong(), "nostr:${noteBech32(eventId)}")
            }
        val viewportIds =
            cards.takeLast(INITIAL_PRESENTATION_EVENT_CARD_HOLD_WINDOW).mapTo(HashSet()) { it.messageIdHex }
        val allEventIds = (1..MANY_CARDS).map { index -> "event:${index.toString(16).padStart(64, '0')}" }
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(*cards.toTypedArray()),
            cacheRead = {},
        ).use { fixture ->
            fixture.composesRow = { it in viewportIds }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.openedWithACard() && fixture.composed.size >= viewportIds.size }
            assertFalse("no viewport card composes Loading", LOADING in fixture.composed.map(::describe))
            fixture.awaitIdleCondition { allEventIds.all { fixture.controller.eventCardSnapshots[it] != null } }
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.size >= MANY_CARDS }
            val states = fixture.composed.map(::describe)
            assertFalse("no card composes Loading", LOADING in states)
            assertEquals(MANY_CARDS, states.toSet().size)
        }
    }

    /** A cache read that never answers cannot hold the conversation past the card budget. */
    @Test
    fun cacheReadBeyondTheBudgetStillPublishesTheConversation() {
        val blocked = CountDownLatch(1)
        val fixture = cardConversation(cacheRead = { blocked.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) })
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.isHoldingInitialPageForEventCards }
            assertFalse("a held page is not yet published", fixture.controller.hasPublishedAuthoritativeTimeline)
            assertTrue("nothing composes while the page is held", fixture.composed.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS + 1L),
            )
            fixture.awaitIdleCondition(fixture::openedWithACard)
            assertTrue(fixture.controller.hasPublishedAuthoritativeTimeline)
            assertFalse(fixture.controller.isHoldingInitialPageForEventCards)
            assertEquals("past the budget the card resolves itself", LOADING, describe(fixture.composed.first()))
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** A first page that names no card is published at once, as before, without waiting for any card budget. */
    @Test
    fun pageWithoutCardsIsPublishedWithoutTheHold() {
        cardConversation(cacheRead = {}, plaintext = "plain hello").use { fixture ->
            fixture.awaitIdleCondition { fixture.controller.hasPublishedAuthoritativeTimeline }
            assertFalse(fixture.controller.isHoldingInitialPageForEventCards)
            assertEquals(listOf(MESSAGE_ID), timelineMessageIds(fixture.controller))
            assertEquals(0, fixture.cacheReads.get())
        }
    }

    /** A conversation whose first page holds one message, by default naming a previously resolved card. */
    private fun cardConversation(
        cacheRead: () -> Unit,
        plaintext: String = "nostr:$NOTE",
    ) = EventCardConversationFixture(
        composeRule = composeRule,
        snapshotPage = timelinePage(timelineRecord(MESSAGE_ID, 1uL, plaintext = plaintext)),
        cacheRead = cacheRead,
    )

    private companion object {
        val MESSAGE_ID = "d1".repeat(32)
        const val MANY_CARDS = 40
    }
}
