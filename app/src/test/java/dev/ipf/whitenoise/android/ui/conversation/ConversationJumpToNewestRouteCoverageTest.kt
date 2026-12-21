package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.isLoadingOlder
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.TimeZone

/** Records every frame showing Jump to newest; a reader who never left the tail must never see it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationJumpToNewestRouteCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var controller: ConversationController? = null
    private var timeline: ScriptedConversationTimelineSubscription? = null
    private var publishCount = 0
    private val history = mutableListOf<TimelineMessageRecordFfi>()
    private val evidence = JumpRouteTailEvidence()
    private val originalTimeZone = TimeZone.getDefault()

    /** Closes the live controller and restores the default time zone. */
    @After
    fun releaseFixture() {
        controller?.onCleared()
        TimeZone.setDefault(originalTimeZone)
    }

    /** A one-line send, then a draft that wraps over several lines, each reveal at the tail without the control. */
    @Test
    fun sendingOneLineThenAMultiLineDraftNeverShowsJumpToNewest() {
        val context = mountAtLiveTail()
        listOf("One line", "First\nsecond\nthird\nfourth\nfifth").forEach { draft ->
            val shown = framesShowingJump { sendDraft(context, draft) }
            assertEquals(
                "Jump to newest shown for ${draft.lines().size} lines on frames $shown",
                emptyList<Int>(),
                shown,
            )
        }
    }

    /** The engine replacing a pending send with its confirmed record keeps the control hidden. */
    @Test
    fun theEngineConfirmingASendNeverShowsJumpToNewest() {
        val context = mountAtLiveTail()
        sendDraft(context, "Confirmed")
        settle(60)
        val shown =
            framesShowingJump {
                emitLatest(sentRecord("c1".repeat(32), "Confirmed"))
            }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /** A short incoming message joins the tail the reader follows without the control. */
    @Test
    fun anIncomingMessageAtTheTailNeverShowsJumpToNewest() {
        mountAtLiveTail()
        val shown =
            framesShowingJump {
                emitLatest(timelineRecord("d1".repeat(32), 200uL, "Hello from a friend"))
            }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /** A second send while the first is still revealing keeps the control hidden throughout. */
    @Test
    fun twoQuickSendsNeverShowJumpToNewest() {
        val context = mountAtLiveTail()
        val shown =
            framesShowingJump {
                sendDraft(context, "Quick one", settleFrames = 2)
                sendDraft(context, "Quick two", settleFrames = 0)
            }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /** A window parked at first unread returns to the latest before a tail reader sends (#4805). */
    @Test
    fun aParkedWindowAtTheNewestMessageReturnsToTheLatest() {
        mountAtLiveTail(opening = ConversationAnchorKindFfi.FIRST_UNREAD)
        val shown = framesShowingJump(frames = 30) {}
        val scripted = checkNotNull(timeline)
        assertEquals("the parked window must return to the latest once", 1, scripted.returnToLatestCallCount)
        assertTrue(checkNotNull(controller).window.followsLatest)
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /** Settling in history parks the window at a visible row so arrivals do not trim it (#4805). */
    @Test
    fun settlingInHistoryParksAFollowingWindowAtAVisibleRow() {
        mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST)
        val scripted = checkNotNull(timeline)
        val installed = checkNotNull(scripted.installedWindow)
        scripted.anchorReplies += installed.page
        scripted.beforeAnchorReply = {
            val revision = installed.frame.revision.let { it.copy(sequence = it.sequence + 1uL) }
            val retained = windowFrame(ConversationAnchorKindFfi.RETAINED).copy(revision = revision)
            scripted.installedWindow = InstalledConversationWindow(installed.page, retained)
        }
        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, height * 0.8f))
        }
        settle(30)
        assertEquals("a drag still under the finger must not park", emptyList<String>(), scripted.anchorReports)
        list.performTouchInput { up() }
        settle(90)
        assertTrue(evidence.viewport?.mode is ConversationScrollMode.ReadingHistory)
        assertEquals("the window must park once", 1, scripted.anchorReports.size)
        val parkedAt = scripted.anchorReports.single()
        assertNotEquals("parked away from the newest message", history.last().messageIdHex, parkedAt)
        composeRule.onNodeWithTag(messageBubbleRowTestTag(parkedAt), useUnmergedTree = true).assertIsDisplayed()
        assertFalse(checkNotNull(controller).window.followsLatest)
    }

    /** A fling parks the window only at rest, at a row still on screen. */
    @Test
    fun aFlingIntoHistoryParksOnlyWhereItComesToRest() {
        mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST)
        val scripted = checkNotNull(timeline)
        val installed = checkNotNull(scripted.installedWindow)
        scripted.anchorReplies += installed.page
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeDown(startY = top + 40f, endY = bottom, durationMillis = 40L)
        }
        settle(150)
        assertEquals("the window must park once", 1, scripted.anchorReports.size)
        val parkedAt = scripted.anchorReports.single()
        composeRule.onNodeWithTag(messageBubbleRowTestTag(parkedAt), useUnmergedTree = true).assertIsDisplayed()
    }

    /** A parked window lands on a loaded tail even while older history and the native return are held. */
    @Test
    @Suppress("LongMethod") // The tap and live-return assertions observe the same held window.
    fun tappingNewestShowsTheLoadedEdgeOnTheNextFrame() {
        val context = mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST, historyRows = 240)
        val scripted = checkNotNull(timeline)
        val conversation = checkNotNull(controller)
        parkInHistory(scripted)

        val newest = routeRecord("d2".repeat(32), 400uL, "Newest unread message")
        emitLatest(newest, hasMoreBefore = true)
        settle(30)
        assertTrue(checkNotNull(evidence.viewport).canScrollBackward)
        val parked = checkNotNull(scripted.installedWindow)
        scripted.latestReplies.clear()
        scripted.latestReplies += parked.copy(frame = parked.frame.next(ConversationAnchorKindFfi.LATEST, by = 2uL))
        val releasePage = CompletableDeferred<Unit>()
        val releaseReturn = CompletableDeferred<Unit>()
        scripted.beforeBackwardsReply = { releasePage.await() }
        scripted.beforeLatestReply = { releaseReturn.await() }
        val page = CoroutineScope(Dispatchers.Main).launch { conversation.loadOlderTimelinePage() }
        try {
            awaitConversationCondition { conversation.isLoadingOlder && scripted.backwardsCallCount > 0 }
            val label = context.getString(R.string.jump_to_newest)
            composeRule.onNode(hasContentDescription(label, substring = true)).performClick()
            settle(1)
            assertTailShows(newest)
            assertTrue(conversation.isLoadingOlder)
            composeRule.onRoot().captureRoboImage(
                "src/test/snapshots/conversation_jump_to_newest_loaded_first_frame.png",
            )
            releasePage.complete(Unit)
            settle(30)
            assertTailShows(newest)
        } finally {
            releasePage.complete(Unit)
            releaseReturn.complete(Unit)
            page.cancel()
        }
        settle(90)
        assertTrue("the parked window returns to live mode", conversation.window.followsLatest)
        val following = routeRecord("d3".repeat(32), 401uL, "First live arrival after the jump")
        emitLatest(following)
        settle(30)
        assertTailShows(following)
    }

    /** One tap reaches the loaded tail, then includes a message that arrives while the window is parking. */
    @Test
    fun tappingNewestReachesAnArrivalOutsideAParkInFlight() {
        val context = mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST, historyRows = 240)
        val scripted = checkNotNull(timeline)
        val conversation = checkNotNull(controller)
        val opened = checkNotNull(scripted.installedWindow)
        val parked = opened.page.copy(hasMoreAfter = true)
        val releasePark = CompletableDeferred<Unit>()
        scripted.anchorReplies += parked
        scripted.beforeAnchorReply = {
            releasePark.await()
            val retained = opened.frame.next(ConversationAnchorKindFfi.RETAINED)
            scripted.installedWindow = InstalledConversationWindow(parked, retained)
        }
        try {
            swipeIntoHistory()
            awaitConversationCondition { scripted.anchorReports.isNotEmpty() }
            assertTrue(conversation.window.followsLatest)
            val label = context.getString(R.string.jump_to_newest)
            composeRule.onNode(hasContentDescription(label, substring = true)).performClick()
            settle(1)
            assertTailShows(history.last())
            assertEquals(
                ConversationScrollMode.ProgrammaticJump(null, ConversationScrollReason.JumpToNewest),
                evidence.viewport?.mode,
            )

            val arrival = routeRecord("d6".repeat(32), 400uL, "Arrival outside the parked window")
            val latest = timelinePage(*(history.drop(1) + arrival).toTypedArray())
            scripted.latestReplies.clear()
            scripted.latestReplies +=
                InstalledConversationWindow(latest, opened.frame.next(ConversationAnchorKindFfi.LATEST, by = 2uL))
            releasePark.complete(Unit)
            settle(90)
            assertEquals("the tap returns the parked window to latest", 1, scripted.returnToLatestCallCount)
            assertTailShows(arrival)
            assertTrue(conversation.window.followsLatest)
        } finally {
            releasePark.complete(Unit)
        }
    }

    /** Tapping Jump to newest with newer rows unloaded pauses automatic prefetch and lands on the latest window. */
    @Test
    @Suppress("LongMethod") // Exercises unloaded jump, mid-jump dual-edge prefetch suppression, and tail settle.
    fun tappingNewestWithUnloadedTailSkipsAutomaticPrefetchAndLandsDirectly() {
        val context = mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST, historyRows = 60)
        val scripted = checkNotNull(timeline)
        val conversation = checkNotNull(controller)
        parkInHistory(scripted)
        val parked = checkNotNull(scripted.installedWindow)
        val unloaded = parked.page.copy(hasMoreBefore = false, hasMoreAfter = true)
        val unloadedFrame = parked.frame.next(parked.frame.anchor.kind)
        scripted.installedWindow = InstalledConversationWindow(unloaded, unloadedFrame)
        scripted.emitWindow(unloaded)
        awaitConversationCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            conversation.hasMoreAfterTimeline
        }

        val newest = routeRecord("d7".repeat(32), 500uL, "Newest message outside loaded window")
        val latestPage = timelinePage(*(history.drop(1) + newest).toTypedArray())
        val returnStarted = CompletableDeferred<Unit>()
        val releaseReturn = CompletableDeferred<Unit>()
        scripted.latestReplies.clear()
        scripted.latestReplies +=
            InstalledConversationWindow(latestPage, unloadedFrame.next(ConversationAnchorKindFfi.LATEST, by = 2uL))
        scripted.beforeLatestReply = {
            returnStarted.complete(Unit)
            releaseReturn.await()
        }
        try {
            val label = context.getString(R.string.jump_to_newest)
            composeRule.onNode(hasContentDescription(label, substring = true)).performClick()
            awaitConversationCondition {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                returnStarted.isCompleted
            }
            val forwardsDuringJump = scripted.forwardsCallCount
            val backwardsDuringJump = scripted.backwardsCallCount
            // Arm both older and newer prefetch flags mid-jump; neither collector may fire while Jump to newest runs.
            val bothEdges = unloaded.copy(hasMoreBefore = true, hasMoreAfter = true)
            val bothEdgesFrame = unloadedFrame.next(parked.frame.anchor.kind)
            scripted.installedWindow = InstalledConversationWindow(bothEdges, bothEdgesFrame)
            scripted.emitWindow(bothEdges)
            awaitConversationCondition {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                conversation.hasMoreBefore && conversation.hasMoreAfterTimeline
            }
            settle(10)
            assertEquals(
                "automatic newer prefetch must pause during Jump to newest",
                forwardsDuringJump,
                scripted.forwardsCallCount,
            )
            assertEquals(
                "automatic older prefetch must pause during Jump to newest",
                backwardsDuringJump,
                scripted.backwardsCallCount,
            )
            releaseReturn.complete(Unit)
            // Advance Compose's paused frame clock so the jump coroutine resumes on AndroidUiDispatcher and measures.
            settle(90)
            assertFalse(conversation.hasMoreAfterTimeline)
            assertTrue(conversation.window.followsLatest)
            assertTailShows(newest)
            assertEquals(1, scripted.returnToLatestCallCount)
            assertEquals(forwardsDuringJump, scripted.forwardsCallCount)
            assertEquals(backwardsDuringJump, scripted.backwardsCallCount)
        } finally {
            releaseReturn.complete(Unit)
        }
    }

    /** The real @ button opens the older of two unread mentions before a second frame can scroll. */
    @Test
    fun tappingMentionShowsTheOldestUnreadMentionOnTheNextFrame() {
        val context = mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST, historyRows = 240)
        val scripted = checkNotNull(timeline)
        parkInHistory(scripted)
        val oldest = routeRecord("d4".repeat(32), 400uL, "Oldest unread mention")
        val later = routeRecord("d5".repeat(32), 450uL, "Later unread mention")
        val between =
            List(24) { i ->
                val id = (500 + i).toString(16).padStart(64, '0')
                val text = "Unread message $i"
                routeRecord(id, (401 + i).toULong(), text)
            }
        publishLiveWindow(listOf(oldest) + between + later, mentions = listOf(oldest.messageIdHex, later.messageIdHex))
        val window = checkNotNull(controller).window
        awaitConversationCondition {
            // Advance the live-window batch timeout on Robolectric's paused looper.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            window.mentionsViewer(oldest.messageIdHex) == true && window.mentionsViewer(later.messageIdHex) == true
        }
        settle(30)
        val label = context.getString(R.string.conversation_jump_to_mention)
        composeRule.onNode(hasContentDescription(label, substring = true)).performTouchInput { click() }
        settle(1)
        val oldestTag = messageBubbleRowTestTag(oldest.messageIdHex)
        composeRule.onNodeWithTag(oldestTag, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(evidence.viewport?.canScrollBackward == true)
        assertEquals("a loaded mention needs no window lookup", 0, scripted.jumpCallCount)
    }

    /** Scrolls far enough from newest to let the window park on the reader's row. */
    private fun parkInHistory(scripted: ScriptedConversationTimelineSubscription) {
        val opened = checkNotNull(scripted.installedWindow)
        scripted.anchorReplies += opened.page
        scripted.beforeAnchorReply = {
            scripted.installedWindow = opened.copy(frame = opened.frame.next(ConversationAnchorKindFfi.RETAINED))
        }
        swipeIntoHistory()
        awaitConversationCondition { !checkNotNull(controller).window.followsLatest }
    }

    /** Moves off the newest edge and waits for the gesture and fling to settle. */
    private fun swipeIntoHistory() {
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeDown(startY = top + 72f, endY = bottom - 72f, durationMillis = 450L)
        }
        settle(90)
    }

    /** Verifies the actual row and the list's physical clamp on the last drawn frame. */
    private fun assertTailShows(record: TimelineMessageRecordFfi) {
        val tag = messageBubbleRowTestTag(record.messageIdHex)
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
        assertFalse("the list is at its physical bottom", checkNotNull(evidence.viewport).canScrollBackward)
    }

    /** Sending from a parked window returns it to the latest as part of the send's reveal. */
    @Test
    fun sendingFromAParkedWindowNeverShowsJumpToNewest() {
        val context = mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST)
        val scripted = checkNotNull(timeline)
        val opened = checkNotNull(scripted.installedWindow)
        scripted.anchorReplies += opened.page
        scripted.beforeAnchorReply = {
            scripted.installedWindow = opened.copy(frame = opened.frame.next(ConversationAnchorKindFfi.RETAINED))
        }
        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performTouchInput {
            down(center)
            moveBy(Offset(0f, height * 0.8f))
            up()
        }
        settle(90)
        assertFalse("the window must have parked", checkNotNull(controller).window.followsLatest)
        val parked = checkNotNull(scripted.installedWindow)
        val releaseReturn = CompletableDeferred<Unit>()
        scripted.beforeLatestReply = { releaseReturn.await() }
        // The opening's own reply is still queued; the send's return must be answered by this newer window.
        val latest = parked.copy(frame = parked.frame.next(ConversationAnchorKindFfi.LATEST, by = 2uL))
        scripted.latestReplies.clear()
        scripted.latestReplies += latest
        // The control was rightly shown while the reader sat in history; let its exit finish once the send begins.
        sendDraft(context, "From history", settleFrames = 30)
        val shown =
            framesShowingJump {
                val held = parked.page.copy(hasMoreAfter = true)
                val heldFrame = parked.frame.next(parked.frame.anchor.kind)
                scripted.installedWindow = InstalledConversationWindow(held, heldFrame)
                scripted.emitWindow(held)
                settle(30)
                releaseReturn.complete(Unit)
            }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
        assertTrue(checkNotNull(controller).window.followsLatest)
        assertEquals(latest.frame.revision, checkNotNull(controller).window.frame?.revision)
    }

    /** A message arriving while the reader follows the newest one never parks a window that follows the latest. */
    @Test
    fun anArrivalAtTheNewestMessageLeavesAFollowingWindowFollowing() {
        mountAtLiveTail(opening = ConversationAnchorKindFfi.LATEST)
        val scripted = checkNotNull(timeline)
        val shown = framesShowingJump { emitLatest(timelineRecord("d1".repeat(32), 200uL, "Hello from a friend")) }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
        assertEquals(emptyList<String>(), scripted.anchorReports)
        assertTrue(checkNotNull(controller).window.followsLatest)
    }

    /** Runs [action], then advances [frames] frames, returning the frame numbers on which the control was present. */
    private fun framesShowingJump(
        frames: Int = 90,
        action: () -> Unit,
    ): List<Int> {
        val shown = mutableListOf<Int>()
        observer = { frame -> if (jumpShown()) shown += frame }
        try {
            action()
            settle(frames)
        } finally {
            observer = null
        }
        return shown.distinct()
    }

    private var observer: ((Int) -> Unit)? = null
    private var frameCounter = 0

    /** True while any node's content description includes the Jump to newest label. */
    private fun jumpShown(): Boolean {
        val label = ApplicationProvider.getApplicationContext<Context>().getString(R.string.jump_to_newest)
        return composeRule
            .onAllNodesWithContentDescriptionSubstring(label)
            .isNotEmpty()
    }

    /** Every node, merged or not, whose content description contains [label]. */
    private fun ComposeContentTestRule.onAllNodesWithContentDescriptionSubstring(label: String) =
        onAllNodes(hasContentDescription(label, substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false)

    /** Types [text] into the composer and presses Send, then waits for the scripted publisher to accept it. */
    private fun sendDraft(
        context: Context,
        text: String,
        settleFrames: Int = 0,
    ) {
        composeRule.onNode(hasSetTextAction()).performTextReplacement(text)
        settle(3)
        val expected = publishCount + 1
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        awaitConversationCondition { publishCount == expected }
        settle(settleFrames)
    }

    /** Delivers one new received row to the mounted conversation. */
    private fun emitLatest(
        record: TimelineMessageRecordFfi,
        hasMoreBefore: Boolean = false,
    ) = publishLiveWindow(listOf(record), hasMoreBefore = hasMoreBefore)

    /** Delivers [records] and their authoritative mention metadata in one native window publication. */
    private fun publishLiveWindow(
        records: List<TimelineMessageRecordFfi>,
        hasMoreBefore: Boolean = false,
        mentions: List<String> = emptyList(),
    ) {
        history += records
        val scripted = checkNotNull(timeline)
        val page = timelinePage(*history.toTypedArray()).copy(hasMoreBefore = hasMoreBefore)
        // The controller commits the installed window, as it does with a native replacement.
        scripted.installedWindow?.let { installed ->
            val kind = installed.frame.anchor.kind
            val frame = installed.frame.next(kind)
            val references = frame.references + mentions.associateWith(::mention)
            scripted.installedWindow = InstalledConversationWindow(page, frame.copy(references = references))
        }
        scripted.emitWindow(page)
    }

    /** Prepared native metadata marks the row as mentioning the viewer. */
    private fun mention(id: String) =
        ConversationMessageReferencesFfi(
            messageIdHex = id,
            sender = ConversationTimelineTestIds.SENDER_ID,
            replyAuthor = null,
            mentions = emptyList(),
            mentionsTruncated = false,
            mentionsViewer = true,
            replyMentions = emptyList(),
            replyMentionsTruncated = false,
            system = null,
            reactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL),
        )

    /** A record the engine reports for this account's own send. */
    private fun sentRecord(
        id: String,
        text: String,
    ): TimelineMessageRecordFfi = timelineRecord(id, 150uL, text).copy(direction = "sent")

    /** Mounts the live route with motion on and settles it at its live tail. */
    private fun mountAtLiveTail(
        opening: ConversationAnchorKindFfi? = null,
        historyRows: Int = 60,
    ): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val conversation = createConversation(opening, historyRows)
        mount(conversation, evidence)
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { evidence.viewport?.mode is ConversationScrollMode.FollowingTail }
        composeRule.mainClock.autoAdvance = false
        settle(30)
        check(!jumpShown()) { "Jump to newest shown before the test acted" }
        return context
    }

    /** Advances [frames] frames, drawing each one and reporting it to the active frame observer. */
    private fun settle(frames: Int) {
        repeat(frames) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            composeRule.drawFrame()
            observer?.invoke(frameCounter)
            frameCounter++
        }
    }

    /** Builds a live controller whose scripted publisher accepts every send as pending. */
    private fun createConversation(
        opening: ConversationAnchorKindFfi?,
        historyRows: Int,
    ): ConversationController {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        history +=
            List(historyRows) { index ->
                val text = if (historyRows > 60 && index % 12 == 0) "History $index\n".repeat(10) else "History $index"
                val id = (index + 1).toString(16).padStart(64, '0')
                val at = (index + 1).toULong()
                if (historyRows > 60) routeRecord(id, at, text) else timelineRecord(id, at, text)
            }
        val scripted = ScriptedConversationTimelineSubscription(timelinePage(*history.toTypedArray()))
        if (opening != null) {
            val page = timelinePage(*history.toTypedArray())
            scripted.installedWindow = InstalledConversationWindow(page, windowFrame(opening))
            scripted.latestReplies += InstalledConversationWindow(page, windowFrame(ConversationAnchorKindFfi.LATEST))
        }
        timeline = scripted
        val subscriptions = ScriptedConversationLiveSubscriptions(listOf(scripted), conversationTimelineTestGroup())
        val appState = conversationTimelineTestAppState(subscriptions.subscriptions)
        appState.draftStore.set(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
            TextFieldValue(""),
        )
        val conversation =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
                markdownParser = { text -> jumpRouteParagraph(text) },
                clockMillis = { 1_672_531_260_000L },
                textPublisher = { _, _, _, _ ->
                    publishCount++
                    SendSummaryFfi(
                        published = 0u,
                        messageIds = listOf("c$publishCount".repeat(32)),
                        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                    )
                },
            )
        controller = conversation
        awaitConversationCondition { conversation.timeline.size == history.size }
        return conversation
    }

    /** Mounts the production conversation screen, read up to its newest row, with [evidence] installed. */
    private fun mount(
        conversation: ConversationController,
        evidence: JumpRouteTailEvidence,
    ) {
        val group = conversationTimelineTestGroup()
        val latest = conversation.timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = conversation.appState,
                        chat =
                            ChatListItem(
                                group = group,
                                latest = null,
                                otherMemberAccount = null,
                                memberCount = 1,
                                memberSnapshot = conversationTimelineMemberSnapshot(),
                                projection = projection,
                            ),
                        controller = conversation,
                        onBack = {},
                    )
                }
            }
        }
    }
}

/** This frame advanced [by] revisions with its MDK anchor outcome set to [kind]. */
private fun dev.ipf.whitenoise.android.state.ConversationWindowFrame.next(
    kind: ConversationAnchorKindFfi,
    by: ULong = 1uL,
) = copy(
    revision = revision.copy(sequence = revision.sequence + by),
    anchor = ConversationAnchorOutcomeFfi(kind, 0u),
)

/** A window sidecar whose MDK anchor outcome is [kind]. */
private fun windowFrame(kind: ConversationAnchorKindFfi) =
    MarmotWindowTestFakes.conversationFrame("Jump route").copy(anchor = ConversationAnchorOutcomeFfi(kind, 0u))

/** Parses [text] as one paragraph with a soft break between its lines. */
private fun jumpRouteParagraph(text: String): MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        truncated = false,
        blocks =
            listOf(
                MarkdownBlockFfi.Paragraph(
                    text.split('\n').flatMapIndexed { index, line ->
                        buildList {
                            if (index > 0) add(MarkdownInlineFfi.SoftBreak)
                            add(MarkdownInlineFfi.Text(line))
                        }
                    },
                ),
            ),
        blankLinesBefore = ByteArray(0),
    )

/** Keeps the latest viewport the screen reported, so a test can wait for a scroll mode. */
private class JumpRouteTailEvidence : ConversationScrollEvidenceSink {
    var viewport: ConversationViewportEvidence? = null

    /** Replaces the kept viewport with the newest one. */
    override fun onViewport(snapshot: ConversationViewportEvidence) {
        viewport = snapshot
    }

    /** Scroll writes are not needed by these tests. */
    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit
}

/** A received message with real paragraph content for the mixed-height route fixtures. */
private fun routeRecord(
    id: String,
    at: ULong,
    text: String,
): TimelineMessageRecordFfi = timelineRecord(id, at, text).copy(contentTokens = jumpRouteParagraph(text))
