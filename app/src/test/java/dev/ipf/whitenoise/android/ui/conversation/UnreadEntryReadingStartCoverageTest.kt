package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE_SETTING
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.navigation.DirectNotificationConversationFixture
import dev.ipf.whitenoise.android.ui.navigation.DirectNotificationConversationHarness
import dev.ipf.whitenoise.android.ui.navigation.NotificationRouteTimelinePresentationFixture
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** Unread entry lands at the first unread message's beginning; a backlog that fits rests at the tail. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class UnreadEntryReadingStartCoverageTest : NotificationRouteTimelinePresentationFixture() {
    /** An expanded first unread message several screens tall opens at its first line and stays there. */
    @Test
    fun tallExpandedUnreadOpensAtItsBeginning() {
        val tall = (1..TALL_BODY_LINES).joinToString("\n") { "unread line $it" }
        verifyEntry(
            unread = listOf(tall, "after 1", "after 2"),
            collapseLongMessages = false,
        ) { evidence ->
            awaitCondition(failureMessage = { "the tall unread row never became the reading anchor" }) {
                (evidence.latest()?.mode as? ConversationScrollMode.ReadingHistory)?.anchorMessageId == FIRST_UNREAD_ID
            }
            composeRule.waitForIdle()
            assertFirstUnreadAtReadingTop()
            val viewport = requireNotNull(evidence.latest())
            assertTrue("the newer unread rows stay reachable below", viewport.canScrollBackward)
        }
    }

    /** A short first unread message followed by more than a screen of unread rows is top-aligned. */
    @Test
    fun shortUnreadWithAScreenOfNewerRowsOpensAtTheTop() {
        verifyEntry(unread = List(LONG_BACKLOG) { "unread $it" }) { evidence ->
            awaitCondition(failureMessage = { "the entry never settled" }) { evidence.latest() != null }
            composeRule.waitForIdle()
            assertFirstUnreadAtReadingTop()
            val viewport = requireNotNull(evidence.latest())
            assertTrue("the newer unread rows stay reachable below", viewport.canScrollBackward)
        }
    }

    /** A few short unread rows that fit keep the newest edge against the composer, with the first unread visible. */
    @Test
    fun fittingUnreadBacklogRestsAtTheNaturalTail() {
        verifyEntry(unread = listOf("unread 0", "unread 1")) { evidence ->
            awaitCondition(failureMessage = { "the entry never settled" }) { evidence.latest() != null }
            composeRule.waitForIdle()
            val viewport = requireNotNull(evidence.latest())
            assertFalse("a fitting backlog keeps the newest edge", viewport.canScrollBackward)
            val firstUnreadTop = bubbleBounds(FIRST_UNREAD_ID).first
            assertTrue("the first unread row is wholly visible", firstUnreadTop >= transcriptTop() - 1f)
        }
    }

    /** A page that stops before the newest message cannot count the whole backlog, so the chat list's number stays. */
    @Test
    fun unreadLineKeepsTheChatListCountWhenNewerMessagesAreNotLoaded() {
        verifyEntry(unread = List(LONG_BACKLOG) { "unread $it" }, unloadedUnread = LONG_BACKLOG) {
            assertUnreadLineSays("60 unread messages")
            assertFirstUnreadAtReadingTop()
        }
    }

    /** A page that reaches the newest message holds every unread message, so an outdated number is corrected. */
    @Test
    fun unreadLineCorrectsAnOutdatedCountWhenTheNewestMessageIsLoaded() {
        verifyEntry(unread = List(LONG_BACKLOG) { "unread $it" }, chatListUnread = LONG_BACKLOG + 5) {
            assertUnreadLineSays("30 unread messages")
            assertFirstUnreadAtReadingTop()
        }
    }

    /**
     * Mounts the real screen from a chat-list row whose first unread message is [unread]'s first entry.
     * The loaded page stops [unloadedUnread] messages before the newest one.
     */
    private fun verifyEntry(
        unread: List<String>,
        collapseLongMessages: Boolean = true,
        unloadedUnread: Int = 0,
        chatListUnread: Int = unread.size + unloadedUnread,
        assertLanding: (ViewportEvidence) -> Unit,
    ) {
        val harness = DirectNotificationConversationHarness(composeRule)
        val rows = history() + unreadRows(unread)
        val page = timelinePage(*rows.toTypedArray()).copy(hasMoreAfter = unloadedUnread > 0)
        val timeline = ScriptedConversationTimelineSubscription(page)
        if (unloadedUnread > 0) {
            timeline.installedWindow =
                InstalledConversationWindow(page, windowFrame(ConversationAnchorKindFfi.FIRST_UNREAD))
        }
        val scripted = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        val row =
            NotificationScenario.chatListRow(
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                unreadCount = chatListUnread,
                firstUnreadMessageIdHex = FIRST_UNREAD_ID,
                lastReadMessageIdHex = rows[HISTORY_COUNT - 1].messageIdHex,
            )
        val fixture = harness.create(scripted.subscriptions, row)
        val appState = fixture.appState
        val chat = SettingScope.Chat(checkNotNull(appState.settingOwner()), ConversationTimelineTestIds.GROUP_ID)
        runBlocking { appState.saveSetting(LONG_MESSAGE_COLLAPSE_SETTING, chat, collapseLongMessages).getOrThrow() }
        val mounted = mutableStateOf(true)
        val evidence = ViewportEvidence()
        try {
            awaitConversationCondition {
                fixture.controller.hasPublishedAuthoritativeTimeline && !fixture.controller.isLoading
            }
            mount(fixture, mounted, evidence)
            awaitCondition(failureMessage = { "the transcript never revealed" }) { transcriptRevealed() }
            assertLanding(evidence)
        } finally {
            try {
                harness.dispose(fixture, mounted)
            } finally {
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }
    }

    /** Mounts the production screen with the opt-in viewport evidence sink. */
    private fun mount(
        fixture: DirectNotificationConversationFixture,
        mounted: MutableState<Boolean>,
        evidence: ViewportEvidence,
    ) {
        composeRule.setContent {
            if (mounted.value) {
                CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                    WhiteNoiseTheme {
                        ConversationScreen(
                            appState = fixture.appState,
                            chat = fixture.chat,
                            controller = fixture.controller,
                            onBack = {},
                        )
                    }
                }
            }
        }
    }

    /** The unread line shows [text]. */
    private fun assertUnreadLineSays(text: String) {
        composeRule.onNodeWithText(text, useUnmergedTree = true).assertExists()
    }

    /** The first unread row's unread line sits wholly below the reading top, with the bubble right beneath. */
    private fun assertFirstUnreadAtReadingTop() {
        val top = transcriptTop()
        val dividerTop =
            composeRule
                .onNodeWithTag(UNREAD_MESSAGES_DIVIDER_CONTENT_TAG, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .top.value
        val bubbleTop = bubbleBounds(FIRST_UNREAD_ID).first
        assertTrue("the unread line must be wholly visible: $dividerTop vs $top", dividerTop >= top - 1f)
        assertTrue("the unread row must begin at the reading top: $dividerTop vs $top", dividerTop - top <= INSET_DP)
        assertTrue("the bubble must follow the unread line: $bubbleTop vs $dividerTop", bubbleTop > dividerTop)
    }

    /** True once the screen has committed its initial position and revealed the transcript. */
    private fun transcriptRevealed(): Boolean =
        composeRule
            .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** The top of the clear reading viewport, below the header. */
    private fun transcriptTop(): Float =
        composeRule
            .onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            .getUnclippedBoundsInRoot()
            .top.value

    /** The unclipped top and bottom of one bubble row, so a row taller than the viewport is still measured. */
    private fun bubbleBounds(messageId: String): Pair<Float, Float> =
        composeRule
            .onNodeWithTag(messageBubbleRowTestTag(messageId), useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
            .let { it.top.value to it.bottom.value }

    /** Short peer rows already read before the unread backlog. */
    private fun history(): List<TimelineMessageRecordFfi> =
        (0 until HISTORY_COUNT).map { index ->
            timelineRecord(index.toString(16).padStart(2, '0').repeat(32), (index + 1).toULong(), "body $index")
        }

    /** The unread backlog, oldest first; the first row carries [FIRST_UNREAD_ID]. */
    private fun unreadRows(bodies: List<String>): List<TimelineMessageRecordFfi> =
        bodies.mapIndexed { index, body ->
            val id = if (index == 0) FIRST_UNREAD_ID else (0xa0 + index).toString(16).repeat(32)
            timelineRecord(id, (HISTORY_COUNT + 1 + index).toULong(), plaintext = body)
        }

    /** Records every measured production viewport in test memory only. */
    private class ViewportEvidence : ConversationScrollEvidenceSink {
        private val samples = CopyOnWriteArrayList<ConversationViewportEvidence>()

        /** Captures one measured viewport. */
        override fun onViewport(snapshot: ConversationViewportEvidence) {
            samples += snapshot
        }

        /** Writes are not part of this gate's evidence. */
        override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

        /** The newest measured viewport, or null before the first one. */
        fun latest(): ConversationViewportEvidence? = samples.lastOrNull()
    }

    private companion object {
        const val HISTORY_COUNT = 12
        const val TALL_BODY_LINES = 60
        const val LONG_BACKLOG = 30

        /** The native slot plus the divider's widest leading padding, in dp at mdpi. */
        const val INSET_DP = 40f
        val FIRST_UNREAD_ID = "e1".repeat(32)
    }
}
