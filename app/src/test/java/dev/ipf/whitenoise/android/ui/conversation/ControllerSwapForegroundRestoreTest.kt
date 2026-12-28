package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdText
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
import java.time.Duration

/** Returning to the app restores the reading position from the chat on screen, not from one shown there before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ControllerSwapForegroundRestoreTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val evidence = Evidence()
    private val first = Chat("a")
    private val second = Chat("b")
    private var shown by mutableStateOf(first)

    /** Releases both conversations. */
    @After
    fun closeConversations() = listOf(first, second).forEach { it.controller.onCleared() }

    /** A message arrives while the app is away, so the restore has to find the message being read again. */
    @Test
    fun readingPositionSurvivesALeaveAfterTheControllerWasReplaced() {
        val reading = readOlderMessagesInTheSecondChat()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        second.receiveMessage()
        evidence.writes.clear()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        settle()

        assertTrue("the return corrected the position", evidence.writes.isNotEmpty())
        val restored = checkNotNull(evidence.latest).anchor
        assertEquals(reading.messageId to reading.pixelOffset, restored.messageId to restored.pixelOffset)
    }

    /**
     * The return compares the position stored by the swipe with the one read from the list on screen. Reading the
     * first chat's list instead gives another position, so the screen would scroll although nothing changed.
     */
    @Test
    fun returnWithoutChangesDoesNotScrollAfterTheControllerWasReplaced() {
        readOlderMessagesInTheSecondChat()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        evidence.writes.clear()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        settle()

        assertEquals("scroll commands", emptyList<ConversationScrollWriteEvidence>(), evidence.writes)
    }

    /** Replaces the first chat on screen with the second, scrolls up there and returns the position. */
    private fun readOlderMessagesInTheSecondChat(): ConversationScrollAnchor {
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                WhiteNoiseTheme {
                    ConversationScreen(
                        shown.controller.appState,
                        shown.item,
                        controller = shown.controller,
                        onBack = {},
                    )
                }
            }
        }
        composeRule.mainClock.autoAdvance = false
        settle()
        shown = second
        settle()
        composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeDown(startY = top + 72f, endY = bottom - 72f, durationMillis = 450L)
        }
        settle()
        assertTrue("reads older messages", evidence.latest?.mode is ConversationScrollMode.ReadingHistory)
        val reading = checkNotNull(evidence.latest).anchor
        assertTrue("reads the second chat", reading.messageId in second.records.map { it.messageIdHex })
        return reading
    }

    /** Draws enough frames for scrolling and restoring to end. */
    private fun settle() =
        repeat(SETTLE_FRAMES) {
            evidence.viewportCaptureRevision.value++
            composeRule.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MILLIS))
            composeRule.waitForIdle()
            // The restore waits for a frame, which Robolectric does not draw by itself.
            composeRule.runOnUiThread {
                composeRule.activity.window.decorView.viewTreeObserver
                    .dispatchOnPreDraw()
            }
        }

    /** One chat with its own controller and messages. */
    private class Chat(
        private val prefix: String,
    ) {
        var records = List(MESSAGES, ::record)
        private val group = conversationTimelineTestGroup()
        private val live = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val controller =
            ConversationController(
                appState =
                    conversationTimelineTestAppState(
                        ScriptedConversationLiveSubscriptions(listOf(live), group).subscriptions,
                    ),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
                markdownParser = { text -> mdParagraphDoc(mdText(text)) },
            )
        val item =
            ChatListItem(
                group = group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 1,
                memberSnapshot = conversationTimelineMemberSnapshot(),
                projection =
                    chatRow(group.groupIdHex).copy(
                        lastMessage = null,
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = records.last().messageIdHex,
                        lastReadTimelineAt = records.last().timelineAt,
                    ),
            )

        init {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(controller.appState, AppPhase.Ready)
            awaitConversationCondition { controller.timeline.size == records.size && controller.membersVerified }
        }

        /** Publishes one newer message and waits until the controller shows it. */
        fun receiveMessage() {
            records = records + record(records.size)
            live.emitWindow(timelinePage(*records.toTypedArray()))
            awaitConversationCondition {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MILLIS))
                controller.timeline.size == records.size
            }
        }

        private fun record(index: Int): TimelineMessageRecordFfi =
            timelineRecord(
                prefix + index.toString().padStart(63, '0'),
                (index + 1).toULong(),
                plaintext = "Message $prefix $index",
            )
    }

    /** Keeps the newest measured viewport and every scroll command. */
    private class Evidence : ConversationScrollEvidenceSink {
        override val viewportCaptureRevision = mutableLongStateOf(0L)
        val writes = mutableListOf<ConversationScrollWriteEvidence>()
        var latest: ConversationViewportEvidence? = null

        override fun onViewport(snapshot: ConversationViewportEvidence) {
            latest = snapshot
        }

        override fun onWrite(write: ConversationScrollWriteEvidence) {
            writes += write
        }
    }

    private companion object {
        const val MESSAGES = 40
        const val SETTLE_FRAMES = 60
        const val FRAME_MILLIS = 16L
    }
}
