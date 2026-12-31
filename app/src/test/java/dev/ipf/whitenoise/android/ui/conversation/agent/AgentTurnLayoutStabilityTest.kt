package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import android.os.Looper
import androidx.annotation.StringRes
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * An agent starting or finishing on its own never moves a control the reader is about to tap, and never puts Stop
 * where one of them was (#6533). Everything here runs on the real conversation route.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentTurnLayoutStabilityTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val harness = AgentTranscriptHarness()
    private val native = FakeAgentTimeline().apply { records = page(SESSION_ONLY).messages }
    private val window = ScriptedConversationTimelineSubscription(page(SESSION_ONLY))
    private lateinit var controller: ConversationController

    /** Releases the conversation after each test. */
    @After
    fun release() {
        controller.onCleared()
    }

    /** In a group, Jump to newest stays put for a reader up in the history. */
    @Test
    fun aTurnInAGroupLeavesJumpToNewestInPlace() {
        open(group = true)
        readHistory()
        checkControlStays(R.string.jump_to_newest)
    }

    /** In a one-to-one chat the arrow stays put too. */
    @Test
    fun aTurnInAOneToOneChatLeavesJumpToNewestInPlace() {
        open(group = false)
        readHistory()
        checkControlStays(R.string.jump_to_newest)
    }

    /** Without a draft the microphone keeps its place and size. */
    @Test
    fun aTurnInAOneToOneChatLeavesTheMicrophoneInPlace() {
        open(group = false)
        checkControlStays(R.string.voice_message_record)
    }

    /** With a draft Send keeps its place, so a tap meant to send never stops the agent. */
    @Test
    fun aTurnInAOneToOneChatLeavesSendInPlace() {
        open(group = false)
        composeRule.onNode(hasSetTextAction()).performTextInput("One more thing")
        checkControlStays(R.string.send)
    }

    /** The turn that moves no control runs for the chat too: its Stop is in the agent menu, and leaves with it. */
    @Test
    fun theTurnHasItsStopInTheAgentMenu() {
        open(group = false)
        show(TURN_RUNNING)
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        settle()
        val stop = context.getString(R.string.agent_turn_stop_description, "Codex")
        composeRule.onNodeWithContentDescription(stop, useUnmergedTree = true).assertExists()
        show(Int.MAX_VALUE)
        composeRule.onNodeWithContentDescription(stop, useUnmergedTree = true).assertDoesNotExist()
    }

    /** Opens the chat on its history, after the agent's session started and before it does any work. */
    private fun open(group: Boolean) {
        val appState = harness.appState("Codex", native.marmot())
        val unstarted = harness.controller(appState, group = group, direct = !group)
        val chatGroup = unstarted.group
        unstarted.onCleared()
        appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(listOf(window), chatGroup).subscriptions
        controller =
            harness.controller(appState, group, direct = !group, events = native::openEvents, started = true)
        awaitConversationCondition { controller.timeline.size == page(SESSION_ONLY).messages.size }
        val newest = controller.timeline.last().record
        val chat =
            ChatListItem(
                group = controller.group,
                latest = null,
                otherMemberAccount = null,
                memberCount = if (group) 3 else 2,
                memberSnapshot = null,
                projection =
                    chatRow(chatGroup.groupIdHex).copy(
                        groupName = chatGroup.name,
                        lastMessage = null,
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = newest.messageIdHex,
                        lastReadTimelineAt = newest.recordedAt,
                    ),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(appState = appState, chat = chat, controller = controller, onBack = {})
            }
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty()
        }
        settle()
    }

    /** Scrolls up into the history, far enough for the way back to show. */
    private fun readHistory() {
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        settle()
    }

    /** The control named [label] has the same bounds before, during and after a turn, and no Stop shows up. */
    private fun checkControlStays(
        @StringRes label: Int,
    ) {
        composeRule.waitForIdle()
        val before = boundsOf(label)
        assertTrue("${context.getString(label)} is on screen", before.width > 0f && before.height > 0f)

        show(TURN_RUNNING)
        assertEquals("a turn started", before, boundsOf(label))
        val stop = context.getString(R.string.agent_turn_stop_description, "Codex")
        composeRule.onAllNodesWithContentDescription(stop, useUnmergedTree = true).assertCountEquals(0)

        show(Int.MAX_VALUE)
        assertEquals("the turn finished", before, boundsOf(label))
    }

    private fun boundsOf(
        @StringRes label: Int,
    ): Rect =
        composeRule
            .onNode(hasContentDescription(context.getString(label), substring = true))
            .fetchSemanticsNode()
            .boundsInRoot

    /** Delivers the window holding the first [events] of the agent's session and waits until the chat has it. */
    private fun show(events: Int) {
        val page = page(events)
        native.records = page.messages
        val reads = window.nextWindowCallCount
        window.emitWindow(page)
        awaitConversationCondition { window.nextWindowCallCount > reads }
        // The controller gathers live windows for a moment before it shows them.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LIVE_WINDOW_BATCH_MS))
        awaitConversationCondition {
            controller.timeline.map { it.record.messageIdHex } == page.messages.map { it.messageIdHex }
        }
        settle()
    }

    /** Lets every running animation end. */
    private fun settle() {
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()
    }

    private companion object {
        /** The chat's history followed by the first [events] of the agent's recorded session. */
        fun page(events: Int): TimelinePageFfi {
            val rows = history + AgentRecordingFixtures.load(RECORDING, events = events, firstId = history.size + 1)
            return timelinePage(*rows.mapNotNull { it.projected }.toTypedArray())
        }

        const val WAIT_MS = 10_000L
        const val RECORDING = "codex_approval_allowed"
        const val SESSION_ONLY = 2
        const val TURN_RUNNING = 3
        const val LIVE_WINDOW_BATCH_MS = 10L
        const val SETTLE_MS = 1_000L
        val history: List<TimelineMessage> =
            (1..40).flatMap { AgentRecordingFixtures.load(RECORDING, events = 0, prompt = "History $it", firstId = it) }
    }
}
