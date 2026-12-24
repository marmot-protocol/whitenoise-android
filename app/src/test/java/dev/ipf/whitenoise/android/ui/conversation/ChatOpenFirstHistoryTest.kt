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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * state, and the title bar and composer work throughout the wait.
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

    /** A message sent during the wait is accepted and shown at once, then the page fills in above it. */
    @Test
    fun sendAcceptedWhileThePageIsHeldAppearsAndStaysNewest() {
        val open = heldOpen(history(3))
        mount(open)
        assertNothingDrawnWhileHeld(open)

        composeRule.onNode(hasSetTextAction()).performTextInput(SENT_TEXT)
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        settleUntil { draws.isNotEmpty() }
        assertFalse("the page is still held", open.controller.hasPublishedAuthoritativeTimeline)
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()

        open.release()
        settleUntil { draws.last().messageKeys().containsAll(keys(0..2)) }
        composeRule.onNodeWithText(SENT_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(body(2), useUnmergedTree = true).assertIsDisplayed()
    }

    /** Builds a started chat whose list row previews [preview] and whose first page waits for [HeldOpen.release]. */
    private fun heldOpen(
        records: List<TimelineMessageRecordFfi>,
        preview: TimelineMessageRecordFfi = records.last(),
        firstUnread: Int? = null,
        failure: Throwable? = null,
    ) = HeldOpen(records, preview, firstUnread, failure).also { opens += it }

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
                                chatListOpen = true,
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
        repeat(HELD_STEPS) {
            composeRule.mainClock.advanceTimeBy(HELD_STEP_MILLIS)
            composeRule.waitForIdle()
            drawRoot()
        }
        assertFalse(open.controller.hasPublishedAuthoritativeTimeline)
        assertTrue("a held page must not draw the preview alone: $draws", draws.isEmpty())
        composeRule.onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertCountEquals(0)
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
            if (firstDrawBitmap == null && draws.isNotEmpty()) firstDrawBitmap = bitmap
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

    /** One chat-list open: its app state, row, and a controller whose first page waits on [gate]. */
    private inner class HeldOpen(
        records: List<TimelineMessageRecordFfi>,
        preview: TimelineMessageRecordFfi,
        firstUnread: Int?,
        failure: Throwable?,
    ) {
        private val gate = CountDownLatch(1)
        private val row =
            NotificationScenario
                .chatListRow(
                    groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                    unreadCount = firstUnread?.let { records.size - it } ?: 0,
                    firstUnreadMessageIdHex = firstUnread?.let(::messageId),
                    lastReadMessageIdHex = firstUnread?.let { messageId(it - 1) },
                ).copy(
                    lastMessage =
                        StateRecords.chatListPreview(
                            messageIdHex = preview.messageIdHex,
                            sender = preview.sender,
                            plaintext = preview.plaintext,
                            timelineAt = preview.timelineAt,
                        ),
                )
        private val timeline =
            ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray())).apply {
                beforeSnapshotReply = {
                    gate.await()
                    failure?.let { throw it }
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

        /** Lets the first page reply. */
        fun release() = gate.countDown()
    }

    private companion object {
        const val MESSAGE_KEY_PREFIX = "msg:"
        const val SENT_TEXT = "Sent while waiting"
        const val HELD_STEPS = 5
        const val HELD_STEP_MILLIS = 100L
        const val SETTLE_TIMEOUT_MILLIS = 10_000L
    }
}
