package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentStartupWindow
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone
import java.util.concurrent.CountDownLatch

/**
 * Opens chats whose list row carries a preview of the newest message while the first page is held (#5880). The
 * preview alone never paints: the first visible transcript is the positioned page, or the chat's empty or failed
 * state, and the title bar and composer work throughout the wait. A message sent during the wait is accepted at once
 * and appears together with that page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatOpenFirstHistoryTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val opens = mutableListOf<HeldOpen>()
    private val shown = mutableStateOf<HeldOpen?>(null)
    private val slidingIn = mutableStateOf(false)
    private val draws = mutableListOf<ConversationTranscriptDraw>()
    private val originalTimeZone = TimeZone.getDefault()
    private var firstDrawBitmap: Bitmap? = null
    private var backCount = 0
    private var rootView: View? = null

    /** Pins the message times that the baseline shows. */
    @Before
    fun setUp() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    /** Unmounts the screen, then releases every held page and controller. */
    @After
    fun tearDown() {
        ConversationTranscriptDrawProbe.observer = null
        composeRule.runOnIdle { shown.value = null }
        composeRule.waitForIdle()
        opens.forEach { open ->
            open.release()
            open.releaseOlder()
            open.releaseDeferredJump()
            open.controller.onCleared()
        }
        TimeZone.setDefault(originalTimeZone)
    }

    /** Back and the composer respond while the page is held, then the newest message and its neighbors appear. */
    @Test
    fun headerBackAndComposerWorkUntilTheWholePageAppears() {
        val open = heldOpen(history(3))
        mount(open)
        assertNothingDrawnWhileHeld(open)

        composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        assertEquals(1, backCount)
        composeRule.onNode(hasSetTextAction()).performTextInput("Draft while waiting")
        composeRule.onNode(hasSetTextAction()).assertTextContains("Draft while waiting")
        assertNothingDrawnWhileHeld(open)

        open.release()
        assertEquals(keys(0..2), firstDraw(open).messageKeys())
        checkNotNull(firstDrawBitmap).captureRoboImage("src/test/snapshots/chat_open_first_history_frame.png")
    }

    /** A draw that lands between the page's arrival and its first composed frame still shows nothing. */
    @Test
    fun drawBeforeTheArrivedPageIsComposedShowsNoMessage() {
        val open = heldOpen(history(3))
        mount(open)
        assertNothingDrawnWhileHeld(open)

        composeRule.mainClock.autoAdvance = false
        open.release()
        awaitConversationCondition { open.controller.hasPublishedAuthoritativeTimeline }
        drawRoot()
        composeRule.mainClock.autoAdvance = true
        assertTrue("the preview must not paint once its page is in: $draws", draws.isEmpty())
        assertEquals(keys(0..2), firstDraw(open).messageKeys())
    }

    /** A chat that really holds one message shows it once its page confirms that. */
    @Test
    fun oneMessageChatSettlesOnItsOnlyMessage() {
        val open = heldOpen(history(1))
        mount(open)
        assertNothingDrawnWhileHeld(open)
        open.release()
        assertEquals(keys(0..0), firstDraw(open).messageKeys())
        composeRule.onNodeWithText(body(0), useUnmergedTree = true).assertIsDisplayed()
    }

    /** A page that arrives empty settles on the empty state without ever showing the stale preview. */
    @Test
    fun emptyPageSettlesOnTheEmptyState() {
        val open = heldOpen(records = emptyList(), preview = history(1).single())
        mount(open)
        assertNothingDrawnWhileHeld(open)
        open.release()
        settleUntil { isShown(R.string.no_messages_yet) || isShown(R.string.group_empty_only_you_title) }
        assertTrue("the preview must never paint: $draws", draws.all { it.messageKeys().isEmpty() })
        composeRule.onAllNodesWithText(body(0), useUnmergedTree = true).assertCountEquals(0)
    }

    /** A failed first load shows the failure instead of a blank transcript or the lone preview. */
    @Test
    fun failedFirstLoadSettlesOnTheFailure() {
        val open = heldOpen(history(3), failure = IllegalStateException("scripted page failure"))
        mount(open)
        assertNothingDrawnWhileHeld(open)
        open.release()
        settleUntil { isShown(R.string.couldnt_load_conversation) }
        assertTrue("the preview must never paint: $draws", draws.all { it.messageKeys().isEmpty() })
        composeRule.onNodeWithText(context.getString(R.string.retry)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).assertIsDisplayed()
    }

    /** Coming back to a chat whose history is still held in memory draws it on the first frame. */
    @Test
    fun reopeningRetainedHistoryDrawsOnTheFirstFrame() {
        val open = heldOpen(history(3))
        open.release()
        awaitConversationCondition { open.controller.hasPublishedAuthoritativeTimeline }

        composeRule.mainClock.autoAdvance = false
        mount(open)
        drawRoot()
        composeRule.mainClock.autoAdvance = true
        assertEquals(keys(0..2), draws.first().messageKeys())
    }

    /** The preview of the newest message does not draw attention away from the oldest unread one. */
    @Test
    fun unreadChatFirstAppearsAtItsOldestUnreadMessage() {
        val firstUnread = 20
        val open = heldOpen(history(60), firstUnread = firstUnread)
        mount(open)
        assertNothingDrawnWhileHeld(open)
        open.release()
        val first = firstDraw(open).messageKeys()
        assertTrue("first draw must include the oldest unread message: $first", key(firstUnread) in first)
        assertFalse("first draw must not be at the newest message: $first", key(59) in first)
    }

    /** Leaving for another chat mid-load keeps that chat in control when the abandoned page finally replies. */
    @Test
    fun switchingChatsWhileThePageIsHeldLeavesTheReplacementInControl() {
        val abandoned = heldOpen(history(3))
        val replacement = heldOpen(history(count = 4, start = 40))
        mount(abandoned)
        assertNothingDrawnWhileHeld(abandoned)

        composeRule.runOnIdle { shown.value = replacement }
        assertNothingDrawnWhileHeld(replacement)
        abandoned.release()
        awaitConversationCondition { abandoned.controller.hasPublishedAuthoritativeTimeline }
        assertNothingDrawnWhileHeld(replacement)

        replacement.release()
        assertEquals(keys(40..43), firstDraw(replacement).messageKeys())
        assertTrue("the abandoned chat must never draw", draws.none { it.controller === abandoned.controller })
    }

    /** A message sent during the wait appears in the same first draw as the whole page, below its newest message. */
    @Test
    fun sendAcceptedWhileThePageIsHeldAppearsWithTheWholePage() {
        val open = heldOpen(history(3))
        mount(open)
        assertNothingDrawnWhileHeld(open)

        val sent = sendWhileHeld(open)
        open.release()
        assertEquals((keys(0..2) + sent).sorted(), firstDraw(open).messageKeys())
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(body(2), useUnmergedTree = true).assertIsDisplayed()
        assertTrue("the sent message must sit below the page", topOf(SENT_TEXT) > topOf(body(2)))
    }

    /** A message sent before an unread chat's page keeps the newest edge instead of jumping to the unread line. */
    @Test
    fun sendWhileAnUnreadPageIsHeldFirstAppearsAtTheNewestEdge() {
        val open = heldOpen(history(60), firstUnread = 20)
        mount(open)
        assertNothingDrawnWhileHeld(open)
        assertSendOpensAtTheNewestEdge(open)
    }

    /** Without a list preview the sent row is the only one held in memory, and it still waits for its page. */
    @Test
    fun sendWhileAnUnreadPageWithoutAPreviewIsHeldWaitsForThePage() {
        val open = heldOpen(history(60), preview = null, firstUnread = 20)
        mount(open)
        assertNothingDrawnWhileHeld(open)
        assertSendOpensAtTheNewestEdge(open)
    }

    /** A contact shared before an unread chat's page keeps the newest edge too, like any send outside the composer. */
    @Test
    fun contactSharedWhileAnUnreadPageIsHeldFirstAppearsAtTheNewestEdge() {
        val open = heldOpen(history(60), firstUnread = 20)
        mount(open)
        assertNothingDrawnWhileHeld(open)
        val account = checkNotNull(open.controller.boundAccountRef)
        composeRule.runOnIdle {
            checkNotNull(latestCollectionSender(account, ConversationTimelineTestIds.GROUP_ID))
                .sendSharedContact(SharedContact(name = "Ada", phone = "+1 555 0100", email = null))
        }
        awaitConversationCondition { open.sentRow() != null }
        assertNothingDrawnWhileHeld(open)
        assertPageOpensAt(open, checkNotNull(open.sentRow()).presentationId)
    }

    /** A message sent before a saved position is restored keeps the newest edge instead of jumping back. */
    @Test
    fun sendWhileAPageWithASavedPositionIsHeldFirstAppearsAtTheNewestEdge() {
        val open = heldOpen(history(60), savedAt = 20)
        mount(open)
        assertNothingDrawnWhileHeld(open)
        assertSendOpensAtTheNewestEdge(open)
    }

    /** A message sent while an older first unread message is still loading stays in view once that message arrives. */
    @Test
    fun sendWhileAnOlderUnreadMessageLoadsStaysInView() {
        assertSendDuringTheOlderLoadStaysInView(heldOpen(history(120), firstUnread = 20, firstPageSize = 60))
    }

    /** A message sent while an older saved position is still loading stays in view once that position arrives. */
    @Test
    fun sendWhileAnOlderSavedPositionLoadsStaysInView() {
        assertSendDuringTheOlderLoadStaysInView(heldOpen(history(120), savedAt = 20, firstPageSize = 60))
    }

    /** A first load that fails after a send keeps the sent message, without the stale preview, and offers a retry. */
    @Test
    fun failedFirstLoadAfterASendKeepsTheSentMessage() {
        val open = heldOpen(history(3), failure = IllegalStateException("scripted page failure"))
        mount(open)
        assertNothingDrawnWhileHeld(open)

        val sent = sendWhileHeld(open)
        open.release()
        assertEquals(listOf(sent), firstDraw(open).messageKeys())
        settleUntil { isShown(R.string.retry) }
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText(body(2), useUnmergedTree = true).assertCountEquals(0)
    }

    /**
     * A message sent while the chat still slides in shows in its slot, since motion waits for the chat to settle.
     * Motion turning on must neither take the message away nor push the history back down.
     */
    @Test
    fun messageSentWhileTheChatSlidesInStaysOnceTheChatHasSettled() {
        val open = heldOpen(history(60))
        slidingIn.value = true
        mount(open)
        open.release()
        firstDraw(open)
        composeRule.onNode(hasSetTextAction()).performTextInput(SENT_TEXT)
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        awaitConversationCondition { open.controller.timeline.any { it.record.plaintext == SENT_TEXT } }
        repeat(SLIDE_FRAMES) { composeRule.mainClock.advanceTimeByFrame() }
        val shown = paintedTop(SENT_TEXT) to paintedTop(body(59))
        assertTrue("the sent message is below the history: $shown", shown.first > shown.second)

        composeRule.runOnUiThread { slidingIn.value = false }
        val tops =
            List(SETTLE_FRAMES) {
                composeRule.mainClock.advanceTimeByFrame()
                paintedTop(SENT_TEXT) to paintedTop(body(59))
            }
        composeRule.mainClock.autoAdvance = true
        val moved = tops.filter { it.first > shown.first + 1f || it.second > shown.second + 1f }
        assertTrue("shown at $shown, then moved back down to $moved", moved.isEmpty())
    }

    /** Where the row that shows [text] is painted, including any motion layer. */
    private fun paintedTop(text: String): Float =
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .positionInRoot.y

    /** Sends into the held [open], then checks that its page first draws, and stays, at the sent message. */
    private fun assertSendOpensAtTheNewestEdge(open: HeldOpen) {
        assertPageOpensAt(open, sendWhileHeld(open))
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()
    }

    /** Releases the first page of [open] and checks that every draw holds the row [sent] below the newest messages. */
    private fun assertPageOpensAt(
        open: HeldOpen,
        sent: String,
    ) {
        open.release()
        firstDraw(open)
        drawHeldSteps()
        val misplaced = draws.map { it.messageKeys() }.filterNot { it.containsAll(listOf(key(58), key(59), sent)) }
        assertTrue("every draw must hold the sent message and its neighbors: $misplaced", misplaced.isEmpty())
    }

    /** Sends into [open] after its first page, while its older entry message loads, and checks it stays in view. */
    private fun assertSendDuringTheOlderLoadStaysInView(open: HeldOpen) {
        mount(open)
        assertNothingDrawnWhileHeld(open)
        open.release()
        settleUntil { open.timeline.jumpCallCount == 1 }
        drawHeldSteps()
        assertTrue("nothing may paint before the entry is placed: $draws", draws.isEmpty())

        val sent = send(open)
        open.releaseOlder()
        firstDraw(open)
        settleUntil { open.timeline.returnToLatestCallCount == 1 }
        drawHeldSteps()
        val keys = draws.map { it.messageKeys() }
        assertTrue("every draw must hold the sent message: $keys", keys.all { sent in it })
        assertTrue("the newest messages must stay above it: $keys", keys.last().containsAll(listOf(key(118), key(119))))
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()
    }

    /** A window at the first unread message that is busy for a while still brings the chat to a message sent in it. */
    @Test
    fun sendInAnUnreadWindowReachesTheMessageOnceTheEngineAnswers() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85, busyReplies = 12)
        mount(open)
        open.release()
        firstDraw(open)
        send(open)
        assertRestsAtSent(open)
    }

    /** A message sent before any history was drawn stays in view while such a window is still busy. */
    @Test
    fun sendBeforeABusyUnreadWindowStaysInView() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85, busyReplies = 12)
        mount(open)
        sendWhileHeld(open)
        open.release()
        firstDraw(open)
        drawPastEveryRetry()
        val last = draws.last().messageKeys()
        assertTrue("the sent message must be in view: $last", checkNotNull(open.sentRow()).presentationId in last)
    }

    /** With an engine that answers at once, the messages after that window load too, above the sent message. */
    @Test
    fun sendBeforeAnUnreadWindowReachesTheMessageWhenTheEngineAnswersAtOnce() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85)
        val upToNewest = agentStartupWindow(history(120).drop(35), firstUnreadId = messageId(60))
        open.timeline.beforeForwardsReply = {
            open.timeline.installedWindow = upToNewest.copy(page = upToNewest.page.copy(hasMoreAfter = false))
        }
        mount(open)
        sendWhileHeld(open)
        open.release()
        firstDraw(open)
        assertRestsAtSent(open)
    }

    /** A keyboard that opens while a send still returns to the newest messages leaves that send in charge. */
    @Test
    fun keyboardOpeningDuringASendKeepsTheSentMessageInView() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85)
        val latestGate = CompletableDeferred<Unit>()
        open.timeline.beforeLatestReply = { latestGate.await() }
        sendBeforeTheKeyboard(open)
        latestGate.complete(Unit)
        assertRestsAtSent(open)
    }

    /** The same keyboard restores the reading position when the newest messages cannot be reached. */
    @Test
    fun keyboardOpeningDuringAFailedReturnKeepsTheReadingPosition() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85, returnFails = true)
        val latestGate = CompletableDeferred<Unit>()
        open.timeline.beforeLatestReply = { latestGate.await() }
        val before = sendBeforeTheKeyboard(open)
        latestGate.complete(Unit)
        settleUntil { open.timeline.returnToLatestCallCount >= SEND_RETURN_ATTEMPTS }
        assertReadingPlaceStays(before)
    }

    /** A keyboard that opens between two attempts of a send to return to the newest messages leaves it in charge. */
    @Test
    fun keyboardOpeningBetweenTheRetriesOfASendKeepsTheSentMessageInView() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85, busyReplies = 12)
        sendBeforeTheKeyboard(open, returnsBefore = 2)
        assertRestsAtSent(open)
    }

    /** A reader who scrolls while the opened keyboard waits for a send keeps that position. */
    @Test
    fun scrollWhileTheKeyboardWaitsForASendKeepsTheReadersPosition() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85, returnFails = true)
        val latestGate = CompletableDeferred<Unit>()
        open.timeline.beforeLatestReply = { latestGate.await() }
        sendBeforeTheKeyboard(open)
        val chosen = scrollBack()
        latestGate.complete(Unit)
        assertStaysAt(chosen)
    }

    /** The control: a keyboard that opens without a send stays among the unread messages and asks for no window. */
    @Test
    fun keyboardOpeningWithoutASendKeepsTheReadingPosition() {
        val open = heldOpen(history(120), firstUnread = 60, parkedRows = 35..85)
        mount(open)
        open.release()
        firstDraw(open)
        composeRule.onNode(hasSetTextAction()).performClick()
        drawHeldSteps()
        val before = readingPlace()
        openKeyboard()
        assertReadingPlaceStays(before)
        assertEquals(0, open.timeline.returnToLatestCallCount)
    }

    /** A send that cannot reach the newest messages gives the opening chat back its first unread message. */
    @Test
    fun failedReturnAfterASendOpensAtTheOlderUnreadMessage() =
        assertFailedReturnOpensAtTheOlderMessage(
            heldOpen(history(120), firstUnread = 20, firstPageSize = 60, returnFails = true),
        )

    /** A send that cannot reach the newest messages gives the opening chat back its saved reading position. */
    @Test
    fun failedReturnAfterASendOpensAtTheOlderSavedPosition() =
        assertFailedReturnOpensAtTheOlderMessage(
            heldOpen(history(120), savedAt = 20, firstPageSize = 60, returnFails = true),
        )

    /** Sends into [open] while its older entry message loads and checks that the failed return shows that message. */
    private fun assertFailedReturnOpensAtTheOlderMessage(open: HeldOpen) {
        mount(open)
        open.release()
        settleUntil { open.timeline.jumpCallCount == 1 }
        send(open)
        open.releaseOlder()
        settleUntil { open.timeline.returnToLatestCallCount > 0 }
        settleUntil { draws.lastOrNull()?.messageKeys()?.contains(key(20)) == true }
        drawHeldSteps()
        assertTrue("the chat must stay at the older message", key(20) in draws.last().messageKeys())
    }

    /** A reader who scrolls while the return to the newest messages runs keeps that position once it is refused. */
    @Test
    fun scrollDuringAReturnThatIsRefusedKeepsTheReadersPosition() {
        val open = openWithDeferredJump(firstUnread = 20)
        val latestGate = CompletableDeferred<Unit>()
        open.timeline.beforeLatestReply = { latestGate.await() }
        sendDuringTheDeferredJump(open)
        settleUntil { open.timeline.returnToLatestCallCount == 1 }
        val chosen = scrollBack()
        latestGate.complete(Unit)
        open.releaseOlder()
        assertStaysAt(chosen)
    }

    /** A reader who scrolls after the refused return, while the unread message loads, keeps that position. */
    @Test
    fun scrollWhileTheUnreadMessageLoadsAfterARefusedReturnKeepsTheReadersPosition() {
        assertScrollDuringTheReentryStays(openWithDeferredJump(firstUnread = 20))
    }

    /** A reader who scrolls after the refused return, while the saved position loads, keeps that position. */
    @Test
    fun scrollWhileTheSavedPositionLoadsAfterARefusedReturnKeepsTheReadersPosition() {
        assertScrollDuringTheReentryStays(openWithDeferredJump(savedAt = 20))
    }

    /** Jump to newest, tapped after the refused return while the unread message loads, ends at the newest messages. */
    @Test
    fun jumpToNewestAfterARefusedReturnEndsAtTheNewestMessages() {
        val open = openWithDeferredJump(firstUnread = 20)
        sendDuringTheDeferredJump(open)
        settleUntil { open.timeline.jumpCallCount == 2 }
        drawHeldSteps()
        open.allowReturn()
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.jump_to_newest), substring = true)
            .performClick()
        drawHeldSteps()
        open.releaseOlder()
        drawPastEveryRetry()
        val last = draws.last().messageKeys()
        assertFalse("the older message must not take the chat back: $last", key(20) in last)
        assertTrue("the chat must end at the newest messages: $last", key(119) in last)
    }

    /**
     * A chat whose first page has neither the newest messages nor its entry message, with an engine that is not ready
     * for the first jump to that message and refuses every return to the newest messages.
     */
    private fun openWithDeferredJump(
        firstUnread: Int? = null,
        savedAt: Int? = null,
    ) = HeldOpen(
        records = history(120),
        preview = null,
        firstUnread = firstUnread,
        failure = null,
        savedAt = savedAt,
        firstPageSize = 60,
        parkedRows = 65..105,
        returnFails = true,
        defersFirstJump = true,
    ).also { opens += it }

    /** Mounts [open] and sends while the engine still holds the first jump, which then answers not-ready. */
    private fun sendDuringTheDeferredJump(open: HeldOpen) {
        mount(open)
        open.release()
        settleUntil { open.timeline.jumpCallCount == 1 }
        send(open)
        open.releaseDeferredJump()
    }

    /** Scrolls while the entry message loads again after the refused return and checks that the reader stays there. */
    private fun assertScrollDuringTheReentryStays(open: HeldOpen) {
        sendDuringTheDeferredJump(open)
        settleUntil { open.timeline.jumpCallCount == 2 }
        assertTrue("the return must have been refused first", open.timeline.returnToLatestCallCount > 0)
        val chosen = scrollBack()
        open.releaseOlder()
        assertStaysAt(chosen)
    }

    /** Drags the messages down as a reader does and returns the rows that then rest in view. */
    private fun scrollBack(): List<String> {
        drawHeldSteps()
        val before = draws.last().messageKeys()
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown(durationMillis = 500) }
        repeat(SETTLE_FRAMES) { drawHeldSteps() }
        return draws.last().messageKeys().also { assertNotEquals("the reader must have scrolled", before, it) }
    }

    /** Draws until every scripted answer has settled and checks that the reader still sees [chosen]. */
    private fun assertStaysAt(chosen: List<String>) {
        drawPastEveryRetry()
        assertEquals("the reader's position must stay", chosen, draws.last().messageKeys())
    }

    /**
     * The newest message in view, or [message], and how far its lower edge is above the composer. A keyboard takes its
     * height from the top of the transcript, so that distance stays the same while the reading position does.
     */
    private fun readingPlace(message: String? = null): Pair<String, Float> {
        val text = message ?: body((0 until HISTORY_SIZE).last { key(it) in draws.last().messageKeys() })
        val row = composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val composer = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode()
        return text to composer.positionInRoot.y - row.positionInRoot.y - row.size.height
    }

    /** Draws past every retry of a send and checks that the message at [before] still stands there. */
    private fun assertReadingPlaceStays(before: Pair<String, Float>) {
        drawPastEveryRetry()
        val after = readingPlace(before.first)
        assertEquals("$before must not move, but stands at $after", before.second, after.second, 1f)
    }

    /** Raises the keyboard over the lower part of the screen and draws until it rests there. */
    private fun openKeyboard() {
        composeRule.runOnUiThread {
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, KEYBOARD_PX))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(checkNotNull(rootView).rootView, insets)
        }
        drawHeldSteps()
    }

    /** Draws for longer, on the Compose clock, than a send keeps asking for the newest messages. */
    private fun drawPastEveryRetry() = repeat(RETRY_DRAWS) { drawHeldSteps() }

    /** Waits until the chat stands at the sent message, then checks that it stays there. */
    private fun assertRestsAtSent(open: HeldOpen) {
        val sentRows = listOf(checkNotNull(open.sentRow()).presentationId, key(119))
        settleUntil { draws.last().messageKeys().containsAll(sentRows) }
        drawPastEveryRetry()
        val last = draws.last().messageKeys()
        assertTrue("the chat must rest at the sent message: $last", last.containsAll(sentRows))
    }

    /**
     * Opens [open] with the composer already focused, as a restored draft leaves it, and sends as soon as the unread
     * messages show. The keyboard then opens while the return to the newest messages is still running, after it has
     * asked [returnsBefore] times. Returns the reading place before the send.
     */
    private fun sendBeforeTheKeyboard(
        open: HeldOpen,
        returnsBefore: Int = 1,
    ): Pair<String, Float> {
        mount(open)
        composeRule.onNode(hasSetTextAction()).performTextInput(SENT_TEXT)
        open.release()
        firstDraw(open)
        drawHeldSteps()
        val before = readingPlace()
        val sent = tapSend(open)
        settleUntil { open.timeline.returnToLatestCallCount >= returnsBefore }
        assertFalse("the return must still be running", draws.last().messageKeys().containsAll(listOf(sent, key(119))))
        openKeyboard()
        return before
    }

    /** Sends from the composer and returns the sent row's key. */
    private fun send(open: HeldOpen): String {
        composeRule.onNode(hasSetTextAction()).performTextInput(SENT_TEXT)
        return tapSend(open)
    }

    /** Taps Send for the text already in the composer and returns the sent row's key. */
    private fun tapSend(open: HeldOpen): String {
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        awaitConversationCondition { open.sentRow() != null }
        return checkNotNull(open.sentRow()).presentationId
    }

    /** Sends from the composer, checks that nothing paints while the page is held, and returns the sent row's key. */
    private fun sendWhileHeld(open: HeldOpen): String = send(open).also { assertNothingDrawnWhileHeld(open) }

    /** The top edge of the row that shows [text]. */
    private fun topOf(text: String): Float =
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot.top

    /**
     * Builds a started chat whose list row previews [preview], if any, and whose page waits for [HeldOpen.release].
     * The page holds the newest [firstPageSize] messages, and [savedAt] is the message a saved position returns to.
     * With [parkedRows] the chat opens on that part of the history around its first unread message instead. The engine
     * then answers the first [busyReplies] returns to the newest messages with not-ready, or with [returnFails] none.
     */
    private fun heldOpen(
        records: List<TimelineMessageRecordFfi>,
        preview: TimelineMessageRecordFfi? = records.last(),
        firstUnread: Int? = null,
        failure: Throwable? = null,
        savedAt: Int? = null,
        firstPageSize: Int = records.size,
        parkedRows: IntRange? = null,
        busyReplies: Int = 0,
        returnFails: Boolean = false,
    ) = HeldOpen(records, preview, firstUnread, failure, savedAt, firstPageSize, parkedRows, busyReplies, returnFails)
        .also { opens += it }

    /** Shows [open] the way a Chats row does and starts collecting what each root draw paints. */
    private fun mount(open: HeldOpen) {
        observeDraws()
        shown.value = open
        composeRule.setContent {
            rootView = LocalView.current
            WhiteNoiseTheme {
                Box(Modifier.fillMaxSize()) {
                    shown.value?.let { current ->
                        key(current) {
                            ConversationScreen(
                                appState = current.appState,
                                chat = current.chat,
                                controller = current.controller,
                                onBack = { backCount++ },
                                restoredScrollSnapshot = current.saved,
                                chatListOpen = true,
                                routeTransitionInProgress = slidingIn.value,
                            )
                        }
                    }
                }
            }
        }
    }

    /** Starts collecting transcript draws afresh; a new observer also drops the probe's last painted layer. */
    private fun observeDraws() {
        draws.clear()
        ConversationTranscriptDrawProbe.observer = { draw -> if (draw.visibleItemKeys.isNotEmpty()) draws += draw }
    }

    /** Draws through both loader grace periods and checks that [open] shows neither a message nor a loader. */
    private fun assertNothingDrawnWhileHeld(open: HeldOpen) {
        drawHeldSteps()
        assertFalse(open.controller.hasPublishedAuthoritativeTimeline)
        assertTrue("a held page must not draw the preview alone: $draws", draws.isEmpty())
        composeRule.onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertCountEquals(0)
    }

    /** Draws a frame after each of a few clock steps, past both loader grace periods. */
    private fun drawHeldSteps() {
        repeat(HELD_STEPS) {
            composeRule.mainClock.advanceTimeBy(HELD_STEP_MILLIS)
            composeRule.waitForIdle()
            drawRoot()
        }
    }

    /** Draws until [open] first paints a transcript and returns that draw. */
    private fun firstDraw(open: HeldOpen): ConversationTranscriptDraw {
        settleUntil { draws.isNotEmpty() }
        return draws.first().also { assertTrue(it.controller === open.controller) }
    }

    /** Draws a frame between checks until [condition] holds. */
    private fun settleUntil(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = SETTLE_TIMEOUT_MILLIS) {
            composeRule.waitForIdle()
            drawRoot()
            condition()
        }

    /** Draws the root view once with the transcript probe armed, keeping the first frame that shows a transcript. */
    private fun drawRoot() =
        composeRule.runOnUiThread {
            val view = checkNotNull(rootView)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            val done = ConversationTranscriptDrawProbe.beginRootDraw()
            view.draw(Canvas(bitmap))
            done?.invoke()
            if (firstDrawBitmap == null && draws.isNotEmpty()) firstDrawBitmap = bitmap else bitmap.recycle()
        }

    /** True when any node shows the string [id]. */
    private fun isShown(id: Int): Boolean =
        composeRule
            .onAllNodesWithText(context.getString(id), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** The drawn message rows, oldest first, without date or unread dividers. */
    private fun ConversationTranscriptDraw.messageKeys(): List<String> =
        visibleItemKeys.map(Any::toString).filter { it.startsWith(MESSAGE_KEY_PREFIX) }.sorted()

    /** Builds [count] received messages numbered from [start]. */
    private fun history(
        count: Int,
        start: Int = 0,
    ) = (start until start + count).map { timelineRecord(messageId(it), (it + 1).toULong(), body(it)) }

    /** The message ID of the message numbered [index]. */
    private fun messageId(index: Int) = "%064x".format(index + 1)

    /** The text of the message numbered [index]. */
    private fun body(index: Int) = "Message number $index"

    /** The transcript row key of the message numbered [index]. */
    private fun key(index: Int) = MESSAGE_KEY_PREFIX + messageId(index)

    /** The transcript row keys of the messages numbered [range]. */
    private fun keys(range: IntRange) = range.map(::key)

    /**
     * One chat-list open: its app state, row, and a controller whose first page waits on [gate]. When that page leaves
     * out the unread or saved message, the window around that message waits on [olderGate].
     */
    private inner class HeldOpen(
        records: List<TimelineMessageRecordFfi>,
        preview: TimelineMessageRecordFfi?,
        firstUnread: Int?,
        failure: Throwable?,
        savedAt: Int?,
        firstPageSize: Int,
        parkedRows: IntRange? = null,
        busyReplies: Int = 0,
        returnFails: Boolean = false,
        defersFirstJump: Boolean = false,
    ) {
        private val gate = CountDownLatch(1)
        private val olderGate = CompletableDeferred<Unit>()
        private val deferredJumpGate = CompletableDeferred<Unit>()
        private val historyIds = records.map { it.messageIdHex }
        val saved = savedAt?.let { ConversationScrollSnapshot(it, 0, key(it), messageId(it)) }
        private val row =
            NotificationScenario
                .chatListRow(
                    groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                    unreadCount = firstUnread?.let { records.size - it } ?: 0,
                    firstUnreadMessageIdHex = firstUnread?.let(::messageId),
                    lastReadMessageIdHex = firstUnread?.let { messageId(it - 1) },
                ).copy(
                    lastMessage =
                        preview?.let {
                            StateRecords.chatListPreview(
                                messageIdHex = it.messageIdHex,
                                sender = it.sender,
                                plaintext = it.plaintext,
                                timelineAt = it.timelineAt,
                            )
                        },
                )
        private val latestWindow = agentStartupWindow(records.takeLast(firstPageSize), firstPageSize < records.size)
        private val olderWindow =
            (firstUnread ?: savedAt)?.takeIf { firstPageSize < records.size }?.let {
                val older = records.dropLast(firstPageSize)
                agentStartupWindow(older, hasMoreBefore = false, firstUnreadId = messageId(it))
            }
        private val parkedWindow =
            parkedRows?.let {
                agentStartupWindow(records.slice(it), firstUnreadId = messageId(checkNotNull(firstUnread ?: savedAt)))
            }
        private val busy = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)
        private val refused = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TERMINAL, null)
        val timeline =
            ScriptedConversationTimelineSubscription(
                (parkedWindow ?: latestWindow).page,
                forwardsOutcomes =
                    MutableList(if (busyReplies > 0 || returnFails) MANY_ANSWERS else 0) {
                        if (returnFails) refused else busy
                    },
                jumpOutcomes =
                    listOfNotNull(busy.takeIf { defersFirstJump })
                        .plus(listOfNotNull(olderWindow, olderWindow).map { TimelinePageOutcome.Advanced(it.page) })
                        .map(ConversationJumpOutcome::Window)
                        .toMutableList(),
            ).apply {
                if (!returnFails) latestReplies += latestWindow
                latestOutcomes += List(busyReplies) { busy }
                beforeJumpReply = {
                    if (defersFirstJump && jumpCallCount == 1) {
                        deferredJumpGate.await()
                    } else {
                        olderGate.await()
                        installedWindow = olderWindow
                    }
                }
                beforeSnapshotReply = {
                    gate.await()
                    failure?.let { throw it }
                    parkedWindow?.let { installedWindow = it }
                }
            }
        val appState: WhiteNoiseAppState =
            conversationTimelineTestAppState(
                ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup()).subscriptions,
            )
        val chat =
            ChatListItem(
                group = conversationTimelineTestGroup(),
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection = row,
            )
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                initialChatListRow = row,
                initialTimelinePreview = row.lastMessage,
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                groupRecoveryStatusReader = { _, id -> GroupRecoveryStatusFfi(id, false, 0u, 0u, emptyList()) },
                startOnConstruction = true,
                markdownParser = { StateRecords.markdown() },
                textPublisher = { _, _, _, _ ->
                    SendSummaryFfi(
                        published = 1u,
                        messageIds = listOf("e5".repeat(32)),
                        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                    )
                },
            )

        /** The row of the message sent during the wait, once the send is accepted. */
        fun sentRow() = controller.timeline.singleOrNull { it.record.messageIdHex !in historyIds }

        /** Lets the first page reply. */
        fun release() = gate.countDown()

        /** Lets the window around the older unread or saved message reply. */
        fun releaseOlder() = olderGate.complete(Unit)

        /** Lets the next return to the newest messages reach them. */
        fun allowReturn() {
            timeline.latestReplies += latestWindow
        }

        /** Lets the first jump answer not-ready. */
        fun releaseDeferredJump() = deferredJumpGate.complete(Unit)
    }

    private companion object {
        const val MESSAGE_KEY_PREFIX = "msg:"
        const val SENT_TEXT = "Sent while waiting"
        const val HELD_STEPS = 5
        const val HISTORY_SIZE = 120
        const val SEND_RETURN_ATTEMPTS = 8

        // Eight draws of half a second pass the seven pauses of 250 ms between a send's eight attempts.
        const val RETRY_DRAWS = 8
        const val KEYBOARD_PX = 300
        const val MANY_ANSWERS = 1_000
        const val SLIDE_FRAMES = 6
        const val SETTLE_FRAMES = 30
        const val HELD_STEP_MILLIS = 100L
        const val SETTLE_TIMEOUT_MILLIS = 10_000L
    }
}
