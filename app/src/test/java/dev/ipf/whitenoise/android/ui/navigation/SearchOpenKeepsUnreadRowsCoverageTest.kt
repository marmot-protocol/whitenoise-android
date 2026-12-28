package dev.ipf.whitenoise.android.ui.navigation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.ConversationTranscriptDrawProbe
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Invariant gate: opening an unread chat from a search result marks read only what the reader could see. While the
 * result is still being found, the list waits hidden at the first unread message, and those rows must stay unread.
 *
 * Every test steps single frames and draws each one, so a row counts as shown only once a frame painted it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SearchOpenKeepsUnreadRowsCoverageTest : NotificationRouteTimelinePresentationFixture() {
    /** The hit's older window replaces the unread rows, which nobody saw. */
    @Test fun olderHitKeepsTheHiddenUnreadRowsUnread() {
        withUnreadChat(olderWindow()) { open ->
            open.mount(OLDER_HIT, chatListOpen = true, fromSearch = true)
            open.awaitJumpRequested()
            open.settle()
            assertFalse("the landing is still hidden", open.revealed())
            open.jumpGate.complete(Unit)
            open.awaitRevealed()
            open.settle()
            assertTrue("the hit is on screen", rowShown(OLDER_HIT))
            open.assertNoUnreadRowRead()
            assertEquals(LAST_READ, open.fixture.controller.lastReadMessageId)
        }
    }

    /** A hit the opening page already holds needs no other window, but the list still waited at the unread rows. */
    @Test fun hitInsideTheOpeningPageKeepsTheUnreadRowsUnread() {
        withUnreadChat { open ->
            open.mount(OPENING_PAGE_HIT, chatListOpen = true, fromSearch = true)
            open.awaitRevealed()
            open.settle()
            assertTrue("the hit is on screen", rowShown(OPENING_PAGE_HIT))
            open.assertNoUnreadRowRead()
        }
    }

    /** A failed landing puts the reader back at the first unread message, so the rows now shown count. */
    @Test fun failedLandingMarksOnlyTheRowsItReturnsTo() {
        val timedOut = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TIMED_OUT, null)
        withUnreadChat(ConversationJumpOutcome.Window(timedOut)) { open ->
            open.mount(OLDER_HIT, chatListOpen = true, fromSearch = true)
            open.awaitJumpRequested()
            open.settle()
            assertEquals(emptyList<String>(), open.submittedReads)
            open.jumpGate.complete(Unit)
            open.awaitRevealed()
            open.settle()
            assertTrue("back at the first unread row", rowShown(UNREAD.first()))
            open.assertReadsWerePainted()
        }
    }

    /**
     * A reader who scrolls before the landing settles ends it, but the window it asked for still arrives. Its rows
     * replace the unread ones before a frame showed them.
     */
    @Test fun readerScrollBeforeTheLandingSettlesKeepsTheReplacedRowsUnread() {
        withUnreadChat(olderWindow()) { open ->
            open.mount(OLDER_HIT, chatListOpen = true, fromSearch = true)
            open.awaitJumpRequested()
            composeRule.onRoot().performTouchInput { swipeDown(startY = centerY, endY = centerY + height / 4f) }
            open.settle()
            assertEquals(emptyList<String>(), open.submittedReads)
            open.jumpGate.complete(Unit)
            open.awaitRevealed()
            open.settle()
            open.assertNoUnreadRowRead()
        }
    }

    /** Leaving while the landing is hidden marks nothing. */
    @Test fun leavingBeforeTheLandingSettlesMarksNothing() {
        withUnreadChat(olderWindow()) { open ->
            open.mount(OLDER_HIT, chatListOpen = true, fromSearch = true)
            open.awaitJumpRequested()
            open.settle()
            composeRule.runOnIdle { open.mounted.value = false }
            open.settle()
            open.jumpGate.complete(Unit)
            open.settle()
            assertEquals(emptyList<String>(), open.submittedReads)
        }
    }

    /** An ordinary open reads the unread rows it shows, and its unread count only falls. */
    @Test fun ordinaryUnreadOpenStillMarksTheRowsItShows() {
        withUnreadChat { open ->
            open.mount(focus = null, chatListOpen = true, fromSearch = false)
            open.awaitRevealed()
            open.settle()
            assertTrue("the first unread row is on screen", rowShown(UNREAD.first()))
            assertTrue("the unread count was shown", open.unreadCounts.isNotEmpty())
            assertEquals("the unread count rose", open.unreadCounts.sortedDescending(), open.unreadCounts)
            open.assertReadsWerePainted()
        }
    }

    /** Voice message, playback and attachment destinations share one landing that never hides the transcript. */
    @Test fun playbackToAnOlderMessageMarksOnlyPaintedRows() {
        assertDestinationMarksOnlyPaintedRows(OLDER_HIT, fromSearch = false)
    }

    /** The same landing when the opening page already holds the message. */
    @Test fun playbackInsideTheOpeningPageMarksOnlyPaintedRows() {
        assertDestinationMarksOnlyPaintedRows(OPENING_PAGE_HIT, fromSearch = false)
    }

    /** A profile's last message lands as a search result, but over a transcript that is already shown. */
    @Test fun profileToAnOlderMessageMarksOnlyPaintedRows() {
        assertDestinationMarksOnlyPaintedRows(OLDER_HIT, fromSearch = true)
    }

    /** The same landing when the opening page already holds the message. */
    @Test fun profileInsideTheOpeningPageMarksOnlyPaintedRows() {
        assertDestinationMarksOnlyPaintedRows(OPENING_PAGE_HIT, fromSearch = true)
    }

    /** Opens [target] over a transcript that is not hidden, then checks each read against the frames before it. */
    private fun assertDestinationMarksOnlyPaintedRows(
        target: String,
        fromSearch: Boolean,
    ) {
        withUnreadChat(olderWindow()) { open ->
            open.jumpGate.complete(Unit)
            open.mount(target, chatListOpen = false, fromSearch = fromSearch)
            open.awaitRevealed()
            open.settle()
            assertTrue("the message is on screen", rowShown(target))
            open.assertReadsWerePainted(someExpected = false)
        }
    }

    /** Whether the message row [id] is composed and on screen. */
    private fun rowShown(id: String): Boolean =
        composeRule
            .onAllNodesWithTag(messageBubbleRowTestTag(id), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty() &&
            composeRule.onNodeWithTag(messageBubbleRowTestTag(id), useUnmergedTree = true).isDisplayed()

    /** The answer to an exact jump: a window of older rows that does not reach the unread ones. */
    private fun olderWindow(): ConversationJumpOutcome =
        ConversationJumpOutcome.Window(
            TimelinePageOutcome.Advanced(timelinePage(*records(OLDER).toTypedArray()).copy(hasMoreAfter = true)),
        )

    /** Opens a chat with [READ] read and [UNREAD] unread rows, and answers one exact jump with [jumpOutcome]. */
    private fun withUnreadChat(
        jumpOutcome: ConversationJumpOutcome? = null,
        block: (UnreadOpen) -> Unit,
    ) {
        val timeline =
            ScriptedConversationTimelineSubscription(
                timelinePage(*records(READ + UNREAD).toTypedArray()),
                jumpOutcomes = listOfNotNull(jumpOutcome).toMutableList(),
            )
        val jumpGate = CompletableDeferred<Unit>()
        timeline.beforeJumpReply = { jumpGate.await() }
        val scripted = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        val row =
            NotificationScenario.chatListRow(
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                unreadCount = UNREAD.size,
                firstUnreadMessageIdHex = UNREAD.first(),
                lastReadMessageIdHex = LAST_READ,
            )
        val submittedReads = CopyOnWriteArrayList<String>()
        val harness = DirectNotificationConversationHarness(composeRule)
        val runtime = AppMarmotRuntime("search-open", readRecordingRuntime(submittedReads))
        val fixture = harness.create(scripted.subscriptions, row, marmotRuntime = runtime)
        val mounted = mutableStateOf(true)
        fixture.appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
        composeRule.mainClock.autoAdvance = false
        try {
            val open = UnreadOpen(fixture, mounted, timeline, jumpGate, submittedReads)
            ConversationTranscriptDrawProbe.observer = { draw -> open.paintedKeys.addAll(draw.visibleItemKeys) }
            block(open)
        } finally {
            ConversationTranscriptDrawProbe.observer = null
            jumpGate.complete(Unit)
            composeRule.mainClock.autoAdvance = true
            try {
                harness.dispose(fixture, mounted)
            } finally {
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }
    }

    /** Records each message id handed to the native read marker. */
    private fun readRecordingRuntime(submittedReads: MutableList<String>): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "markTimelineMessageRead" -> {
                    submittedReads += args!![2] as String
                    null
                }
                "cachedIdentityProjections" -> emptyList<Any>()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ReadRecordingRuntime"
                else -> throw IllegalStateException("unexpected call: ${method.name}")
            }
        } as MarmotInterface

    /** One mounted open whose visibility reaches the app state the way the shell publishes it. */
    private inner class UnreadOpen(
        val fixture: DirectNotificationConversationFixture,
        val mounted: MutableState<Boolean>,
        private val timeline: ScriptedConversationTimelineSubscription,
        val jumpGate: CompletableDeferred<Unit>,
        val submittedReads: List<String>,
    ) {
        val paintedKeys = mutableSetOf<Any>()

        /** Each different count on the jump to newest control, in the order frames showed it. */
        val unreadCounts = mutableListOf<Int>()
        private val messageIdsByKey = mutableMapOf<Any, String>()
        private var view: View? = null

        /** Shows the chat with [focus] as its destination, the way the shell passes it. */
        fun mount(
            focus: String?,
            chatListOpen: Boolean,
            fromSearch: Boolean,
        ) {
            composeRule.setContent {
                view = LocalView.current
                if (mounted.value) {
                    WhiteNoiseTheme {
                        ConversationScreen(
                            appState = fixture.appState,
                            chat = fixture.chat,
                            controller = fixture.controller,
                            onBack = {},
                            focusMessageId = focus,
                            focusFromSearch = fromSearch,
                            focusMessageRequestId = 1L,
                            chatListOpen = chatListOpen,
                            onNotificationTimelineVisibilityChanged = { visible ->
                                fixture.appState.setActiveConversationFromUi(
                                    ConversationTimelineTestIds.ACCOUNT_REF.takeIf { visible },
                                    ConversationTimelineTestIds.GROUP_ID.takeIf { visible },
                                )
                            },
                        )
                    }
                }
            }
        }

        /** Steps frames until the landing asked the timeline for its window. */
        fun awaitJumpRequested() = awaitCondition { frameThen { timeline.jumpCallCount >= 1 } }

        /** Steps frames until the transcript is shown. */
        fun awaitRevealed() = awaitCondition { frameThen { revealed() } }

        /** Whether the transcript is shown rather than hidden behind a landing. */
        fun revealed(): Boolean =
            composeRule
                .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                .fetchSemanticsNodes()
                .isNotEmpty()

        /** Lets every pending landing, read and frame finish. */
        fun settle() =
            repeat(SETTLE_FRAMES) {
                frame()
                Thread.sleep(SETTLE_REAL_MILLIS)
            }

        /** An unread row nobody saw must not reach the native read marker. */
        fun assertNoUnreadRowRead() {
            assertEquals("unread rows marked read", emptyList<Int>(), indices(submittedReads.filter { it in UNREAD }))
        }

        /** Each row marked read was painted by an earlier frame. */
        fun assertReadsWerePainted(someExpected: Boolean = true) {
            val reads = submittedReads.filter { it in UNREAD }
            if (someExpected) assertTrue("an unread row was read", reads.isNotEmpty())
            assertEquals("rows marked read but never painted", emptyList<Int>(), indices(reads - paintedRows()))
        }

        /** The message ids of every row a frame painted so far. */
        private fun paintedRows(): Set<String> = paintedKeys.mapNotNull(messageIdsByKey::get).toSet()

        private fun indices(ids: Collection<String>): List<Int> = ids.map(ALL::indexOf)

        private fun frameThen(condition: () -> Boolean): Boolean {
            frame()
            return condition()
        }

        /** Runs one frame and draws it, as a device does. */
        private fun frame() {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            composeRule.runOnUiThread {
                fixture.controller.timeline.forEach { messageIdsByKey[it.presentationId] = it.record.messageIdHex }
                view?.takeIf { it.width > 0 && it.height > 0 }?.let(::draw)
            }
            unreadCount()?.let { count -> if (unreadCounts.lastOrNull() != count) unreadCounts.add(count) }
        }

        /** Draws [root] as one root frame, so the transcript draw probe reports its rows. */
        private fun draw(root: View) {
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            val finished = ConversationTranscriptDrawProbe.beginRootDraw()
            root.draw(Canvas(bitmap))
            finished?.invoke()
            bitmap.recycle()
        }

        /** The unread count the jump to newest control speaks, if it shows one. */
        private fun unreadCount(): Int? =
            composeRule
                .onAllNodesWithContentDescription("Jump to newest", substring = true)
                .fetchSemanticsNodes()
                .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription) }
                ?.joinToString()
                ?.filter(Char::isDigit)
                ?.toIntOrNull()
    }

    private companion object {
        const val SETTLE_FRAMES = 90
        const val SETTLE_REAL_MILLIS = 3L
        const val OLDER_ROWS = 80
        const val ROWS_PER_SECTION = 40

        // Farther from the window's newer edge than the rows a list prefetches, so no further page is asked for.
        const val OLDER_HIT_ROW = 30
        val ALL = (0 until OLDER_ROWS + ROWS_PER_SECTION * 2).map { it.toString(16).padStart(2, '0').repeat(32) }
        val OLDER = ALL.take(OLDER_ROWS)
        val READ = ALL.drop(OLDER_ROWS).take(ROWS_PER_SECTION)
        val UNREAD = ALL.takeLast(ROWS_PER_SECTION)
        val LAST_READ = READ.last()
        val OLDER_HIT = OLDER[OLDER_HIT_ROW]
        val OPENING_PAGE_HIT = READ[ROWS_PER_SECTION / 4]

        fun records(ids: List<String>): List<TimelineMessageRecordFfi> =
            ids.map { id -> timelineRecord(id, (ALL.indexOf(id) + 1).toULong(), "body ${ALL.indexOf(id)}") }
    }
}
