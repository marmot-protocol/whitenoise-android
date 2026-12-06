package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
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
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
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
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * Drives the production conversation route frame by frame and records every frame on which Jump to newest is in the
 * tree. A reader who never scrolled away from the newest message must not see it at all, whatever the send, the
 * engine's confirmation or an arriving message does to the list in between.
 */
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

    /** A one-line send reveals itself at the tail without the control. */
    @Test
    fun sendingOneLineNeverShowsJumpToNewest() {
        val context = mountAtLiveTail()
        val shown = framesShowingJump { sendDraft(context, "One line") }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /** A draft that wraps over several lines grows the tail row without the control. */
    @Test
    fun sendingAMultiLineDraftNeverShowsJumpToNewest() {
        val context = mountAtLiveTail()
        val shown = framesShowingJump { sendDraft(context, "First\nsecond\nthird\nfourth\nfifth") }
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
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

    /**
     * A window MDK opened parked at the first unread message holds every new row back, reporting more after, until it
     * returns to the latest. The reader sitting on the newest message gets it returned before anything is sent, so
     * neither their own sends nor arrivals wait for a newer page with the control shown over them (#4805).
     */
    @Test
    fun aParkedWindowAtTheNewestMessageReturnsToTheLatest() {
        mountAtLiveTail(opening = ConversationAnchorKindFfi.FIRST_UNREAD)
        val shown = framesShowingJump(frames = 30) {}
        val scripted = checkNotNull(timeline)
        assertEquals("the parked window must return to the latest once", 1, scripted.returnToLatestCallCount)
        assertTrue(checkNotNull(controller).window.followsLatest)
        assertEquals("Jump to newest shown on frames $shown", emptyList<Int>(), shown)
    }

    /**
     * A window that follows the latest trims its oldest rows as new ones arrive, and the read observer never reports a
     * reader moving back up. Settling in history therefore parks the window at a row the reader can see, so arrivals
     * are held back instead of trimming the rows they are reading (#4805). A finger still on the glass has not settled.
     */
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

    /**
     * A fling into history keeps moving after the finger lifts, so the window parks only once it has come to rest, at
     * a row still on screen, never at a row the fling carried past.
     */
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

    /**
     * Sending from a window parked in history, even one with nothing after it, returns the window to the latest as
     * part of the send's reveal. A parked engine would otherwise hold the send back and the control would show over
     * it, here modelled by a held-back window that arrives before the slow return answers.
     */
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

    /** Delivers a live window holding the history plus [record] as its newest row. */
    private fun emitLatest(record: TimelineMessageRecordFfi) {
        history += record
        val scripted = checkNotNull(timeline)
        val page = timelinePage(*history.toTypedArray())
        // An installed window is what the controller commits, so it moves with each live window, as MDK's does.
        scripted.installedWindow?.let { installed ->
            val revision = installed.frame.revision.let { it.copy(sequence = it.sequence + 1uL) }
            scripted.installedWindow = InstalledConversationWindow(page, installed.frame.copy(revision = revision))
        }
        scripted.emitWindow(page)
    }

    /** A record the engine reports for this account's own send. */
    private fun sentRecord(
        id: String,
        text: String,
    ): TimelineMessageRecordFfi = timelineRecord(id, 150uL, text).copy(direction = "sent")

    /**
     * Mounts the live route with motion on and settles it at its live tail. [opening] installs an MDK window that
     * opened with that anchor; without one the scripted seam has no window.
     */
    private fun mountAtLiveTail(opening: ConversationAnchorKindFfi? = null): Context {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val conversation = createConversation(opening)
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
            composeRule.onRoot().captureToImage()
            observer?.invoke(frameCounter)
            frameCounter++
        }
    }

    /**
     * Builds a live controller over 60 history rows whose scripted publisher accepts every send as pending. An
     * [opening] installs a window with that anchor outcome; one opened at the first unread message returns to the
     * latest when asked.
     */
    private fun createConversation(opening: ConversationAnchorKindFfi?): ConversationController {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        history +=
            List(60) { index ->
                timelineRecord((index + 1).toString(16).padStart(64, '0'), (index + 1).toULong(), "History $index")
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
