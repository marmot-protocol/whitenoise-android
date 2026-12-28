package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.COLD_CACHE_READ_MILLIS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import dev.ipf.whitenoise.android.ui.conversation.nostr.MAX_CARDS_PER_MESSAGE
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises the envelope against an in-memory AES key; the Keystore provider is covered by instrumented tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class LaterPageEventCardFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val pagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Cancels any page still in flight when a test ends. */
    @After
    fun cancelPaging() {
        pagingScope.cancel()
    }

    /** A cold 400 ms cache read still composes the older card Loaded; the page applies once its cards are read. */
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
                fixture.composed.map(::describe).distinct(),
            )
            assertEquals(listOf(CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID), timelineMessageIds(fixture.controller))
        }
    }

    /** Automatic paging issues the older-window command while the unchanged anchor's card refresh is held. */
    @Test
    fun automaticOlderPageIsRequestedBeforeRefreshingItsUnchangedAnchor() {
        val read = CountDownLatch(1)
        val holdRefresh = AtomicBoolean()
        val anchor = timelineRecord(NEWEST_ID, 3uL, plaintext = "nostr:$NOTE")
        val anchored = timelinePage(anchor).copy(hasMoreBefore = true)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = anchored,
                anchorPage = anchored,
                backwardsPage = timelinePage(timelineRecord(PLAIN_OLDER_ID, 2uL), anchor),
                cacheRead = { if (holdRefresh.get()) read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            val snapshots = fixture.controller.eventCardSnapshots
            fixture.awaitIdleCondition {
                fixture.controller.hasPreparedInitialPresentation && snapshots.isKnown(CARD_STABLE_ID)
            }
            repeat(CONVERSATION_WINDOW_MAX_ROWS.toInt() * MAX_CARDS_PER_MESSAGE) { index ->
                snapshots.put("eviction-$index", NostrEventCardState.NotFound)
            }
            assertFalse(snapshots.isKnown(CARD_STABLE_ID))
            val initialReads = fixture.cacheReads.get()
            holdRefresh.set(true)
            pagingScope.launch { fixture.controller.loadOlder(NEWEST_ID, PagingOrigin.AUTOMATIC) }
            fixture.awaitIdleCondition { fixture.cacheReads.get() > initialReads }
            val pagingEvents = fixture.timelineScript.lifecycleEventOrder
            assertEquals(
                listOf("setVisibleAnchor", "paginateBackwards"),
                pagingEvents.filter { it == "setVisibleAnchor" || it == "paginateBackwards" },
            )
            assertEquals(listOf(NEWEST_ID), timelineMessageIds(fixture.controller))
            read.countDown()
            fixture.awaitIdleCondition { timelineMessageIds(fixture.controller) == listOf(PLAIN_OLDER_ID, NEWEST_ID) }
            assertEquals(initialReads + 1, fixture.cacheReads.get())
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** A card added to the anchor still reads the cache before the edited row can publish. */
    @Test
    fun automaticOlderAnchorWarmsAnEditedCardBeforeItPublishes() {
        val read = CountDownLatch(1)
        val anchor = timelineRecord(NEWEST_ID, 3uL, plaintext = "plain newest")
        val edited = anchor.copy(plaintext = "nostr:$NOTE")
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(anchor).copy(hasMoreBefore = true),
                anchorPage = timelinePage(edited).copy(hasMoreBefore = true),
                backwardsPage = timelinePage(timelineRecord(PLAIN_OLDER_ID, 2uL), edited),
                cacheRead = { read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            pagingScope.launch { fixture.controller.loadOlder(NEWEST_ID, PagingOrigin.AUTOMATIC) }
            fixture.awaitIdleCondition { fixture.cacheReads.get() == 1 }
            assertEquals(0, fixture.timelineScript.backwardsCallCount)
            assertEquals(anchor.plaintext, fixture.controller.timelineRecords[NEWEST_ID]?.plaintext)
            assertTrue(fixture.composed.isEmpty())
            read.countDown()
            fixture.awaitIdleCondition {
                PLAIN_OLDER_ID in timelineMessageIds(fixture.controller) && fixture.composed.isNotEmpty()
            }
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
            assertEquals(1, fixture.cacheReads.get())
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** A cache read that never answers cannot keep the older page back past the card budget. */
    @Test
    fun olderPageCardRowPublishesAtTheBudgetWhenTheReadNeverAnswers() {
        val blocked = CountDownLatch(1)
        val fixture = pagedConversation(cacheRead = { blocked.await(NEVER_ANSWERS_SECONDS, TimeUnit.SECONDS) })
        try {
            val page = fixture.openThenPageOlder()
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            assertEquals(listOf(NEWEST_ID), timelineMessageIds(fixture.controller))
            assertTrue("nothing composes a card during the read", fixture.composed.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS + 1L))
            fixture.awaitIdleCondition { page.advanced != null && fixture.composed.isNotEmpty() }
            assertEquals(true, page.advanced)
            assertEquals(listOf(CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID), timelineMessageIds(fixture.controller))
            assertEquals("past the budget the card resolves itself", LOADING, describe(fixture.composed.first()))
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** An older page with a card row between plain rows is applied in one publish after its read. */
    @Test
    fun olderPageJoinsTheVisibleRowsInOnePublish() {
        val read = CountDownLatch(1)
        val newest = timelineRecord(NEWEST_ID, 4uL, plaintext = "plain newest")
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
                backwardsPage =
                    timelinePage(
                        timelineRecord(PLAIN_OLDEST_ID, 1uL, plaintext = "plain oldest"),
                        timelineRecord(CARD_OLDER_ID, 2uL, plaintext = "nostr:$NOTE"),
                        timelineRecord(PLAIN_OLDER_ID, 3uL, plaintext = "plain older"),
                        newest,
                    ),
                cacheRead = { read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            val page = fixture.openThenPageOlder()
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            assertEquals("no row of the page shows before its read", listOf(NEWEST_ID), fixture.composedOrders.last())
            read.countDown()
            fixture.awaitIdleCondition { page.advanced != null }
            val released = listOf(PLAIN_OLDEST_ID, CARD_OLDER_ID, PLAIN_OLDER_ID, NEWEST_ID)
            assertEquals(released, timelineMessageIds(fixture.controller))
            assertNoRowInsertedAmongVisibleRows(fixture.composedOrders)
            assertEquals(
                "the page's rows appear together, in one frame",
                listOf(listOf(NEWEST_ID), released),
                fixture.composedOrders.filter { it.isNotEmpty() },
            )
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** A plain live window queued behind a warming card window appears after the card row, never among shown rows. */
    @Test
    fun liveWindowBehindAWarmingCardWindowShowsInOrder() {
        val read = CountDownLatch(1)
        val newest = timelineRecord(NEWEST_ID, 1uL, plaintext = "plain newest")
        val card = timelineRecord(CARD_LIVE_ID, 2uL, plaintext = "nostr:$NOTE")
        val plain = timelineRecord(PLAIN_LIVE_ID, 3uL, plaintext = "plain live")
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(newest),
                cacheRead = { read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            fixture.timelineScript.emitWindow(timelinePage(newest, card))
            fixture.awaitIdleCondition { fixture.drainLiveWindows() && fixture.cacheReads.get() >= 1 }
            fixture.timelineScript.emitWindow(timelinePage(newest, card, plain))
            assertEquals(
                "both windows wait for the card read",
                listOf(NEWEST_ID),
                timelineMessageIds(fixture.controller),
            )
            read.countDown()
            fixture.awaitIdleCondition {
                fixture.drainLiveWindows() && PLAIN_LIVE_ID in timelineMessageIds(fixture.controller)
            }
            val shown = listOf(NEWEST_ID, CARD_LIVE_ID, PLAIN_LIVE_ID)
            assertEquals(shown, timelineMessageIds(fixture.controller))
            assertNoRowInsertedAmongVisibleRows(fixture.composedOrders)
            assertTrue(
                "the plain row never showed before the card row",
                fixture.composedOrders.none { PLAIN_LIVE_ID in it && CARD_LIVE_ID !in it },
            )
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** #2238: once under way, the card read completes with the main looper held, needing only one resume. */
    @Test
    fun olderPageCardReadFinishesWithoutTheMainThread() {
        val read = CountDownLatch(1)
        val fixture = pagedConversation(cacheRead = { read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) })
        try {
            val page = fixture.openThenPageOlder()
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }

            // From here on the main looper runs nothing until the read has filled the snapshot.
            read.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_BLOCK_SECONDS)
            val snapshots = fixture.controller.eventCardSnapshots
            while (snapshots[CARD_STABLE_ID] == null && System.nanoTime() < deadline) {
                Thread.sleep(MAIN_HELD_POLL_MILLIS)
            }
            assertTrue(
                "the read needed the main thread before it finished",
                fixture.controller.eventCardSnapshots[CARD_STABLE_ID] != null,
            )
            assertEquals(
                "nothing is applied while the main thread is held",
                listOf(NEWEST_ID),
                timelineMessageIds(fixture.controller),
            )
            fixture.awaitIdleCondition { page.advanced != null && fixture.composed.isNotEmpty() }
            assertEquals(true, page.advanced)
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** An older page that names no card publishes every row at once and never reads the card cache. */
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

    /** The result of one older page, filled in on the main thread when it finishes. */
    private class OlderPage {
        @Volatile var advanced: Boolean? = null

        @Volatile var cardRowShownOnCompletion = false
    }

    /** Composes the conversation, waits for its first page, then pages older on the main thread. */
    private fun EventCardConversationFixture.openThenPageOlder(): OlderPage {
        compose()
        awaitIdleCondition { controller.hasPreparedInitialPresentation && controller.timeline.isNotEmpty() }
        val page = OlderPage()
        pagingScope.launch {
            val advanced = controller.loadOlderTimelinePage()
            page.cardRowShownOnCompletion = CARD_OLDER_ID in timelineMessageIds(controller)
            page.advanced = advanced
        }
        return page
    }

    /** A conversation with one plain first-page message and an older page holding [olderCardText]. */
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

    /** #2238 device path: a visible-row report reaching older own rows reads their cards first, composing Loaded. */
    @Test
    fun ownCardRowFromAVisibleRowReportComposesLoaded() {
        val read = CountDownLatch(1)
        val newest = timelineRecord(NEWEST_ID, 3uL, plaintext = "plain newest").copy(direction = "sent")
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
                anchorPage =
                    timelinePage(
                        timelineRecord(PLAIN_OLDER_ID, 1uL, plaintext = "plain older").copy(direction = "sent"),
                        timelineRecord(CARD_OLDER_ID, 2uL, plaintext = "nostr:$NOTE").copy(direction = "sent"),
                        newest,
                    ),
                cacheRead = { read.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            pagingScope.launch { fixture.controller.reportVisibleMessage(NEWEST_ID) }
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            assertEquals(
                "the reported window waits for its card read",
                listOf(NEWEST_ID),
                timelineMessageIds(fixture.controller),
            )
            read.countDown()
            fixture.awaitIdleCondition { CARD_OLDER_ID in timelineMessageIds(fixture.controller) }
            assertEquals(listOf("$LOADED $EVENT_ID"), fixture.composed.map(::describe).distinct())
            assertEquals(
                listOf(listOf(NEWEST_ID), listOf(PLAIN_OLDER_ID, CARD_OLDER_ID, NEWEST_ID)),
                fixture.composedOrders.filter { it.isNotEmpty() },
            )
        } finally {
            read.countDown()
            fixture.close()
        }
    }

    /** Moves the clock just past the live batch drain and returns true to lead a wait condition. */
    private fun EventCardConversationFixture.drainLiveWindows(): Boolean {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LIVE_DRAIN_STEP_MILLIS))
        return controller.timeline.isNotEmpty()
    }

    /** Fails when a frame inserts a row among, or reorders, rows the previous frame showed together. */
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
        val PLAIN_OLDEST_ID = "c3".repeat(32)
        val CARD_LIVE_ID = "e1".repeat(32)
        val PLAIN_LIVE_ID = "e2".repeat(32)
        const val LIVE_DRAIN_STEP_MILLIS = 8L
        const val MAIN_HELD_POLL_MILLIS = 5L
        val CARD_STABLE_ID = "event:$EVENT_ID"

        /** Far longer than any wait in these tests, so a read that "never answers" cannot unblock one by chance. */
        const val NEVER_ANSWERS_SECONDS = 120L
    }
}
