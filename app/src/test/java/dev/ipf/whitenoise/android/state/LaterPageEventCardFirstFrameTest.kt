package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.COLD_CACHE_READ_MILLIS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises the envelope against an in-memory AES key; the Keystore provider is covered by instrumented tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class LaterPageEventCardFirstFrameTest : EventCardLaterPageTestBase() {
    @Test
    fun olderPageCardComposesLoadedAfterASlowCacheRead() {
        pagedConversation(cacheRead = { Thread.sleep(COLD_CACHE_READ_MILLIS) }).use { fixture ->
            val page = fixture.openThenPageOlder()
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            assertEquals("the page waits for its read", listOf(NEWEST_ID), timelineMessageIds(fixture.controller))
            assertNull("the page is not applied during its read", page.advanced)
            fixture.awaitIdleCondition { page.advanced != null && fixture.composed.isNotEmpty() }
            assertEquals(true, page.advanced)
            assertTrue("the page finished with its card row on screen", page.cardRowShownOnCompletion)
            assertEquals(
                "no Loading card may compose before the cached card",
                listOf("$LOADED $EVENT_ID"),
                fixture.distinctComposedCardStates(),
            )
            assertEquals(OLDER_PAGE_IDS, timelineMessageIds(fixture.controller))
        }
    }

    @Test
    fun olderPageCardRowPublishesAtTheBudgetWhenTheReadNeverAnswers() {
        val blocked = CountDownLatch(1)
        pagedConversation(latchedCacheRead(blocked, NEVER_ANSWERS_SECONDS)).useWithLatches(blocked) {
            val page = openThenPageOlder()
            awaitIdleCondition { cacheReads.get() >= 1 }
            assertEquals(listOf(NEWEST_ID), timelineMessageIds(controller))
            assertTrue("nothing composes a card during the read", composed.isEmpty())
            advanceMainLooperPast(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS)
            awaitIdleCondition { page.advanced != null && composed.isNotEmpty() }
            assertEquals(true, page.advanced)
            assertEquals(OLDER_PAGE_IDS, timelineMessageIds(controller))
            assertEquals("past the budget the card resolves itself", LOADING, describe(composed.first()))
        }
    }

    @Test
    fun olderPageJoinsTheVisibleRowsInOnePublish() {
        val newest = timelineRecord(NEWEST_ID, 4uL, plaintext = "plain newest")
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage =
                timelinePage(
                    timelineRecord(PLAIN_OLDEST_ID, 1uL, plaintext = "plain oldest"),
                    timelineRecord(CARD_OLDER_ID, 2uL, plaintext = "nostr:$NOTE"),
                    timelineRecord(PLAIN_OLDER_ID, 3uL, plaintext = "plain older"),
                    newest,
                ),
        ) { read ->
            val page = openThenPageOlder()
            awaitIdleCondition { cacheReads.get() >= 1 }
            assertEquals("no row of the page shows before its read", listOf(NEWEST_ID), composedOrders.last())
            read.countDown()
            awaitIdleCondition { page.advanced != null }
            val released = listOf(PLAIN_OLDEST_ID, CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID)
            assertEquals(released, timelineMessageIds(controller))
            assertNoRowInsertedAmongVisibleRows(composedOrders)
            assertEquals(
                "the page's rows appear together, in one frame",
                listOf(listOf(NEWEST_ID), released),
                composedOrders.filter { it.isNotEmpty() },
            )
        }
    }

    @Test
    fun liveWindowBehindAWarmingCardWindowShowsInOrder() {
        val newest = timelineRecord(NEWEST_ID, 1uL, plaintext = "plain newest")
        val card = timelineRecord(CARD_LIVE_ID, 2uL, plaintext = "nostr:$NOTE")
        val plain = timelineRecord(PLAIN_LIVE_ID, 3uL, plaintext = "plain live")
        withLatchedEventCardFixture(snapshotPage = timelinePage(newest)) { read ->
            openAndAwaitReady()
            timelineScript.emitWindow(timelinePage(newest, card))
            awaitIdleCondition { drainLiveWindows() && cacheReads.get() >= 1 }
            timelineScript.emitWindow(timelinePage(newest, card, plain))
            assertEquals("both windows wait for the card read", listOf(NEWEST_ID), timelineMessageIds(controller))
            read.countDown()
            awaitIdleCondition { drainLiveWindows() && PLAIN_LIVE_ID in timelineMessageIds(controller) }
            assertEquals(listOf(NEWEST_ID, CARD_LIVE_ID, PLAIN_LIVE_ID), timelineMessageIds(controller))
            assertNoRowInsertedAmongVisibleRows(composedOrders)
            assertTrue(
                "the plain row never showed before the card row",
                composedOrders.none { PLAIN_LIVE_ID in it && CARD_LIVE_ID !in it },
            )
            assertEquals(listOf("$LOADED $EVENT_ID"), distinctComposedCardStates())
        }
    }

    /** #2238: once under way, the card read completes with the main looper held, needing only one resume. */
    @Test
    fun olderPageCardReadFinishesWithoutTheMainThread() {
        val read = CountDownLatch(1)
        pagedConversation(latchedCacheRead(read)).useWithLatches(read) {
            val page = openThenPageOlder()
            awaitIdleCondition { cacheReads.get() >= 1 }
            read.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_BLOCK_SECONDS)
            val snapshots = controller.eventCardSnapshots
            while (snapshots[CARD_STABLE_ID] == null && System.nanoTime() < deadline) {
                Thread.sleep(MAIN_HELD_POLL_MILLIS)
            }
            assertTrue(
                "the read needed the main thread before it finished",
                controller.eventCardSnapshots[CARD_STABLE_ID] != null,
            )
            assertEquals(
                "nothing is applied while the main thread is held",
                listOf(NEWEST_ID),
                timelineMessageIds(controller),
            )
            awaitIdleCondition { page.advanced != null && composed.isNotEmpty() }
            assertEquals(true, page.advanced)
            assertEquals(listOf("$LOADED $EVENT_ID"), distinctComposedCardStates())
        }
    }

    @Test
    fun olderPageWithoutCardsPublishesAtOnce() {
        pagedConversation(cacheRead = {}, olderCardText = "plain, no card here").use { fixture ->
            val page = fixture.openThenPageOlder()
            fixture.awaitIdleCondition { page.advanced != null }
            assertEquals(true, page.advanced)
            assertTrue("every row was on screen when the page finished", page.cardRowShownOnCompletion)
            assertEquals(listOf(CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID), timelineMessageIds(fixture.controller))
            assertEquals(0, fixture.cacheReads.get())
        }
    }

    /** #2238 device path: a visible-row report reaching older own rows reads their cards first, composing Loaded. */
    @Test
    fun ownCardRowFromAVisibleRowReportComposesLoaded() {
        val newest = timelineRecord(NEWEST_ID, 3uL, plaintext = "plain newest").copy(direction = "sent")
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            anchorPage =
                timelinePage(
                    timelineRecord(PLAIN_OLDER_ID, 1uL, plaintext = "plain older").copy(direction = "sent"),
                    timelineRecord(CARD_OLDER_ID, 2uL, plaintext = "nostr:$NOTE").copy(direction = "sent"),
                    newest,
                ),
        ) { read ->
            openAndAwaitReady()
            testScope.launch { controller.reportVisibleMessage(NEWEST_ID) }
            awaitIdleCondition { cacheReads.get() >= 1 }
            assertEquals(
                "the reported window waits for its card read",
                listOf(NEWEST_ID),
                timelineMessageIds(controller),
            )
            read.countDown()
            awaitIdleCondition { CARD_OLDER_ID in timelineMessageIds(controller) }
            assertEquals(listOf("$LOADED $EVENT_ID"), distinctComposedCardStates())
            assertEquals(
                listOf(listOf(NEWEST_ID), listOf(PLAIN_OLDER_ID, CARD_OLDER_ID, NEWEST_ID)),
                composedOrders.filter { it.isNotEmpty() },
            )
        }
    }

    private class OlderPage {
        @Volatile var advanced: Boolean? = null

        @Volatile var cardRowShownOnCompletion = false
    }

    private fun EventCardConversationFixture.openThenPageOlder(): OlderPage {
        compose()
        awaitIdleCondition { controller.hasPreparedInitialPresentation && controller.timeline.isNotEmpty() }
        val page = OlderPage()
        testScope.launch {
            val advanced = controller.loadOlderTimelinePage()
            page.cardRowShownOnCompletion = CARD_OLDER_ID in timelineMessageIds(controller)
            page.advanced = advanced
        }
        return page
    }

    private fun pagedConversation(
        cacheRead: () -> Unit,
        olderCardText: String = "nostr:$NOTE",
    ): EventCardConversationFixture {
        val newest = timelineRecord(NEWEST_ID, 3uL, plaintext = "plain newest")
        return EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage =
                timelinePage(
                    timelineRecord(CARD_OLDER_ID, 1uL, plaintext = olderCardText),
                    timelineRecord(PLAIN_OLDER_ID, 2uL, plaintext = "plain older"),
                    newest,
                ),
            cacheRead = cacheRead,
        )
    }

    private fun assertNoRowInsertedAmongVisibleRows(orders: List<List<String>>) {
        orders.zipWithNext().forEach { (before, after) ->
            val kept = after.filter { it in before }
            val firstKept = after.indexOfFirst { it in before }
            val keptRun = if (firstKept < 0) emptyList() else after.subList(firstKept, firstKept + kept.size)
            assertEquals("rows moved or were split going from $before to $after", kept, keptRun)
            assertEquals("visible rows reordered going from $before to $after", before.filter { it in after }, kept)
        }
    }

    private companion object {
        val CARD_OLDER_ID = "c1".repeat(32)
        val PLAIN_OLDER_ID = "c2".repeat(32)
        val NEWEST_ID = "d1".repeat(32)
        val OLDER_PAGE_IDS = listOf(CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID)
        val PLAIN_OLDEST_ID = "c3".repeat(32)
        val CARD_LIVE_ID = "e1".repeat(32)
        val PLAIN_LIVE_ID = "e2".repeat(32)
        const val MAIN_HELD_POLL_MILLIS = 5L
        val CARD_STABLE_ID = "event:$EVENT_ID"
        const val NEVER_ANSWERS_SECONDS = 120L
    }
}
