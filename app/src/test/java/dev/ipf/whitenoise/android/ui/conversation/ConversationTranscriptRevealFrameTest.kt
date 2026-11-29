package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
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
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A short cached transcript is at its physical end after its first measure, so it may paint in the frame
 * that measures it instead of waiting for the next composition to see the reveal gate open.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationTranscriptRevealFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var controller: ConversationController? = null

    /** Uninstalls the draw probe and cancels conversation and app-state jobs. */
    @After
    fun releaseFixture() {
        ConversationTranscriptDrawProbe.observer = null
        controller?.let { conversation ->
            conversation.onCleared()
            conversation.appState.mutationsScope.coroutineContext[Job]
                ?.cancel()
        }
    }

    /**
     * Steps a paused frame clock from the first composition. Each step lays out and draws the root, then
     * checks the composition-time reveal tag. The transcript draw must come in an earlier frame than the
     * tag: the draw reads the gate after its own frame's measure, and the tag waits for recomposition.
     */
    @Test
    fun shortCachedTranscriptDrawsInTheFrameThatMeasuresIt() {
        var drawn = false
        ConversationTranscriptDrawProbe.observer = { drawn = true }
        composeRule.mainClock.autoAdvance = false
        val view = mountScreen()

        var firstDrawFrame: Int? = null
        var firstTagFrame: Int? = null
        for (frame in 0 until MAX_FRAMES) {
            if (frame > 0) composeRule.mainClock.advanceTimeByFrame()
            drawRoot(view)
            if (drawn && firstDrawFrame == null) firstDrawFrame = frame
            if (firstTagFrame == null && revealTagPresent()) firstTagFrame = frame
            if (firstDrawFrame != null && firstTagFrame != null) break
        }

        val frames = "first draw frame $firstDrawFrame, composed reveal frame $firstTagFrame"
        assertNotNull("The cached transcript never drew: $frames", firstDrawFrame)
        assertNotNull("The cached transcript never revealed in composition: $frames", firstTagFrame)
        assertTrue(
            "The transcript waited for recomposition before painting: $frames",
            checkNotNull(firstDrawFrame) < checkNotNull(firstTagFrame),
        )
    }

    /** Lays out and draws the root once, as one frame's traversal does, and reports probe evidence. */
    private fun drawRoot(view: View) {
        composeRule.runOnUiThread {
            val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), ARGB)
            val completeRootDraw = ConversationTranscriptDrawProbe.beginRootDraw()
            view.draw(Canvas(bitmap))
            completeRootDraw?.invoke()
            bitmap.recycle()
        }
    }

    private fun revealTagPresent(): Boolean =
        composeRule
            .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** Mounts the production ConversationScreen over two cached messages that fit on screen. */
    private fun mountScreen(): View {
        val group = conversationTimelineTestGroup()
        val records =
            listOf(
                timelineRecord("b1".repeat(32), 1uL, "First message"),
                timelineRecord("b2".repeat(32), 2uL, "Second message"),
            )
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val conversation =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controller = conversation
        awaitConversationCondition {
            conversation.timeline.size == records.size && conversation.hasPublishedAuthoritativeTimeline
        }
        val latest = conversation.timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        lateinit var composeView: View
        composeRule.setContent {
            composeView = LocalView.current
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
        return composeView
    }

    private companion object {
        val ARGB = Bitmap.Config.ARGB_8888
        const val MAX_FRAMES = 12
    }
}
