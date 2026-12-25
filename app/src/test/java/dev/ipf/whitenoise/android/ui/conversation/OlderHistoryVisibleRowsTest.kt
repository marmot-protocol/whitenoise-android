package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import dev.ipf.whitenoise.android.state.CONVERSATION_WINDOW_MAX_ROWS
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.EventCardConversationFixture
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.READ_BLOCK_SECONDS
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineMessageIds
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.nostr.MAX_CARDS_PER_MESSAGE
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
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
import java.util.concurrent.atomic.AtomicBoolean

/** Older history joins the real conversation screen without moving the messages being read (#5902). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class OlderHistoryVisibleRowsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val holdRefresh = AtomicBoolean()
    private val refresh = CountDownLatch(1)
    private val pageReply = CompletableDeferred<Unit>()
    private val evidence = VisibleRowsEvidence()
    private val loaded = List(LOADED_ROWS) { cardRow(it + OLDER_ROWS) }
    private val older = List(OLDER_ROWS) { timelineRecord(rowId(it), (it + 1).toULong(), plaintext = "Older $it") }
    private val fixture =
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage = timelinePage(*loaded.toTypedArray()).copy(hasMoreBefore = true),
            anchorPage = timelinePage(*loaded.toTypedArray()).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(*(older + loaded).toTypedArray()),
            cacheRead = { if (holdRefresh.get()) refresh.await(READ_BLOCK_SECONDS, TimeUnit.SECONDS) },
        )

    /** Releases every held reply before closing the conversation. */
    @After
    fun closeConversation() {
        refresh.countDown()
        pageReply.complete(Unit)
        fixture.close()
    }

    /** A reader partway through the loaded messages keeps every visible row while the older page arrives. */
    @Test
    fun rowsStayPutWhenOlderHistoryLoadsAheadOfTheReader() = assertOlderHistoryKeepsVisibleRows(reachOldestRow = false)

    /** A reader already waiting at the oldest loaded message also keeps every visible row. */
    @Test
    fun rowsStayPutWhenTheReaderWaitsAtTheOldestMessage() = assertOlderHistoryKeepsVisibleRows(reachOldestRow = true)

    /** Lands an automatic older page while the visible cards need a held refresh, comparing the rows on every frame. */
    private fun assertOlderHistoryKeepsVisibleRows(reachOldestRow: Boolean) {
        val oldestLoaded = messageKey(loaded.first().messageIdHex)
        openAtNewest()
        val timeline = fixture.timelineScript
        timeline.beforeBackwardsReply = { pageReply.await() }
        readIntoHistoryUntil { timeline.backwardsCallCount == 1 }
        if (reachOldestRow) readIntoHistoryUntil { oldestLoaded in evidence.latest.keys }
        val reading = evidence.latest
        assertTrue("the reader sees loaded messages", reading.isNotEmpty())
        assertEquals("where the reader waits", reachOldestRow, oldestLoaded in reading.keys)
        evidence.frames.clear()

        evictCardPreviewAndHoldItsRefresh()
        val readsBeforePage = fixture.cacheReads.get()
        pageReply.complete(Unit)
        awaitFrame { fixture.cacheReads.get() > readsBeforePage }
        assertFalse(older.last().messageIdHex in timelineMessageIds(fixture.controller))
        // Draw and record frames while the refresh is still held, well inside the second it may take.
        drawMeasuredFrames(FRAMES_DURING_REFRESH)
        assertFalse(older.last().messageIdHex in timelineMessageIds(fixture.controller))
        refresh.countDown()
        awaitFrame { older.last().messageIdHex in timelineMessageIds(fixture.controller) }
        drawMeasuredFrames(FRAMES_AFTER_PAGE)

        assertEquals((older + loaded).map { it.messageIdHex }, timelineMessageIds(fixture.controller))
        // At the oldest row the new messages fill the space above it, so compare the rows already being read.
        evidence.frames.forEachIndexed { frame, rows ->
            val shown = rows.filterKeys { it in reading }
            assertEquals("visible messages moved on frame $frame", messageEdges(reading), messageEdges(shown))
        }
    }

    /**
     * Where [rows] hold their messages. The oldest loaded row also carries the day label until older messages take it
     * over, so only the edge its message rests on counts there.
     */
    private fun messageEdges(rows: Map<String, IntRange>): Map<String, IntRange> =
        rows.mapValues { (key, edges) ->
            if (key == messageKey(loaded.first().messageIdHex)) edges.first..edges.first else edges
        }

    /** Opens the production screen at its newest message with every card resolved. */
    private fun openAtNewest() {
        fixture.awaitIdleCondition {
            fixture.controller.hasPreparedInitialPresentation &&
                fixture.controller.eventCardSnapshots.isKnown(CARD_STABLE_ID)
        }
        val group = conversationTimelineTestGroup()
        val timeline = fixture.controller.timeline
        val newest = timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = newest.messageIdHex,
                lastReadTimelineAt = newest.recordedAt,
            )
        val chat =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 1,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = projection,
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                WhiteNoiseTheme {
                    ConversationScreen(fixture.appState, chat, controller = fixture.controller, onBack = {})
                }
            }
        }
        composeRule.waitUntil(5_000) { evidence.mode is ConversationScrollMode.FollowingTail }
        composeRule.mainClock.autoAdvance = false
        settle(frames = 30)
        assertEquals("nothing pages before the reader scrolls", 0, fixture.timelineScript.backwardsCallCount)
    }

    /** Pushes the shown card out of the bounded preview cache, then blocks the read that would refresh it. */
    private fun evictCardPreviewAndHoldItsRefresh() {
        val snapshots = fixture.controller.eventCardSnapshots
        repeat(CONVERSATION_WINDOW_MAX_ROWS.toInt() * MAX_CARDS_PER_MESSAGE) { index ->
            snapshots.put("eviction-$index", NostrEventCardState.NotFound)
        }
        assertFalse(snapshots.isKnown(CARD_STABLE_ID))
        holdRefresh.set(true)
    }

    /** Swipes toward older messages, letting each swipe come to rest, until [reached] holds. */
    private fun readIntoHistoryUntil(reached: () -> Boolean) {
        repeat(MAX_SWIPES) {
            if (reached()) return
            composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
                swipeDown(startY = top + 72f, endY = bottom - 72f, durationMillis = 450L)
            }
            settle(frames = 90)
        }
        assertTrue("the reader never got there: ${fixture.describeState()}", reached())
    }

    /** Draws frames until [condition] holds, giving the native threads time to answer in between. */
    private fun awaitFrame(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READ_BLOCK_SECONDS)
        while (!condition()) {
            assertTrue("stalled at ${fixture.describeState()}", System.nanoTime() < deadline)
            settle(frames = 1)
            Thread.sleep(1)
        }
    }

    /** Draws until [count] more frames were measured. The screen may skip reporting one that the next one replaces. */
    private fun drawMeasuredFrames(count: Int) {
        val wanted = evidence.measuredRevisions.size + count
        repeat(count * 2) {
            if (evidence.measuredRevisions.size < wanted) settle(frames = 1)
        }
        assertTrue("the screen stopped reporting its frames", evidence.measuredRevisions.size >= wanted)
    }

    /** Draws [frames] frames of the paused screen and lets posted work run between them. */
    private fun settle(frames: Int) {
        repeat(frames) {
            evidence.viewportCaptureRevision.value++
            composeRule.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MILLIS))
            composeRule.waitForIdle()
        }
    }

    /** Keeps where every measured frame drew each message row. */
    private class VisibleRowsEvidence : ConversationScrollEvidenceSink {
        val frames = mutableListOf<Map<String, IntRange>>()
        val measuredRevisions = mutableSetOf<Long>()
        var latest = emptyMap<String, IntRange>()
        var mode: ConversationScrollMode? = null

        /** Raised before each frame, so a viewport in which nothing moved is still reported. */
        override val viewportCaptureRevision = mutableLongStateOf(0L)

        /** Records the message rows of one measured viewport by their top and bottom edges. */
        override fun onViewport(snapshot: ConversationViewportEvidence) {
            mode = snapshot.mode
            measuredRevisions += snapshot.captureRevision
            latest =
                snapshot.visibleItems
                    .filter { conversationAnchorMessageId(it.key) != null }
                    .associate { it.key to it.offsetPx..it.offsetPx + it.sizePx }
            frames += latest
        }

        /** Row positions are the contract, whichever way they were reached. */
        override fun onWrite(write: ConversationScrollWriteEvidence) = Unit
    }

    private companion object {
        const val LOADED_ROWS = 40
        const val OLDER_ROWS = 20
        const val MAX_SWIPES = 20

        /** Frames drawn while the visible cards wait for their refresh. */
        const val FRAMES_DURING_REFRESH = 5

        /** Frames drawn after the older page joined. */
        const val FRAMES_AFTER_PAGE = 30
        const val FRAME_MILLIS = 16L
        val CARD_STABLE_ID = "event:$EVENT_ID"

        /** The message id of the row at [index], oldest first. */
        fun rowId(index: Int): String = (index + 1).toString(16).padStart(64, '0')

        /** The list key of the message [messageIdHex]. */
        fun messageKey(messageIdHex: String): String = "msg:$messageIdHex"

        /** A received message at [index] that names the fixture's cached event card. */
        fun cardRow(index: Int) = timelineRecord(rowId(index), (index + 1).toULong(), plaintext = "nostr:$NOTE")
    }
}
