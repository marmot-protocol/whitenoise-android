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
     * Steps a paused frame clock from the first composition. Each step draws the root, then checks the
     * composition-time reveal tag. The transcript draw must come in an earlier frame than the tag: the draw
     * reads the gate after its own frame's measure, and the tag waits for recomposition. That early frame
     * must already look like the recomposed one, so rows neither jump nor paint invisibly.
     */
    @Test
    fun shortCachedTranscriptDrawsInTheFrameThatMeasuresIt() {
        var painted: ConversationTranscriptDraw? = null
        ConversationTranscriptDrawProbe.observer = { painted = it }
        composeRule.mainClock.autoAdvance = false
        val (view, messageIds, rowKeys) = mountScreen()

        var firstDraw: Pair<Int, Bitmap>? = null
        var firstTag: Pair<Int, Bitmap>? = null
        for (frame in 0 until MAX_FRAMES) {
            if (frame > 0) composeRule.mainClock.advanceTimeByFrame()
            val bitmap = drawRoot(view)
            val draw = painted
            if (firstDraw == null && draw != null) {
                assertTrue("Frame $frame painted other rows: $draw", draw.messageIds.containsAll(messageIds))
                assertTrue("Frame $frame laid out other rows: $draw", draw.visibleItemKeys.containsAll(rowKeys))
                firstDraw = frame to bitmap
            }
            if (firstTag == null && revealTagPresent()) firstTag = frame to bitmap
            if (firstDraw != null && firstTag != null) break
        }

        val frames = "first draw frame ${firstDraw?.first}, composed reveal frame ${firstTag?.first}"
        val (drawFrame, drawPixels) = checkNotNull(firstDraw) { "The cached transcript never drew: $frames" }
        val (tagFrame, tagPixels) = checkNotNull(firstTag) { "The transcript never revealed in composition: $frames" }
        assertTrue("The transcript waited for recomposition before painting: $frames", drawFrame < tagFrame)
        val difference = pixelDifference(drawPixels, tagPixels)
        assertTrue("The early frame differs from the recomposed one ($frames): $difference", difference == null)
    }

    /** Describes where two frames differ, or returns null when every pixel matches. */
    private fun pixelDifference(
        early: Bitmap,
        later: Bitmap,
    ): String? =
        when {
            early.sameAs(later) -> null
            early.width != later.width || early.height != later.height ->
                "size ${early.width}x${early.height} became ${later.width}x${later.height}"
            else -> changedPixels(early, later)
        }

    /** Bounds the pixels that differ between two frames of the same size. */
    private fun changedPixels(
        early: Bitmap,
        later: Bitmap,
    ): String {
        val changed = mutableListOf<Pair<Int, Int>>()
        for (y in 0 until early.height) {
            for (x in 0 until early.width) if (early.getPixel(x, y) != later.getPixel(x, y)) changed += x to y
        }
        if (changed.isEmpty()) return "bitmap configs differ: ${early.config} and ${later.config}"
        val xs = changed.map { it.first }
        val ys = changed.map { it.second }
        return "${changed.size} pixels in x ${xs.min()}..${xs.max()}, y ${ys.min()}..${ys.max()}"
    }

    /** Draws the root once, as one frame's traversal does, reports probe evidence and returns the pixels. */
    private fun drawRoot(view: View): Bitmap {
        lateinit var bitmap: Bitmap
        composeRule.runOnUiThread {
            assertTrue("The root has no size to draw", view.width > 0 && view.height > 0)
            bitmap = Bitmap.createBitmap(view.width, view.height, ARGB)
            val completeRootDraw = ConversationTranscriptDrawProbe.beginRootDraw()
            view.draw(Canvas(bitmap))
            completeRootDraw?.invoke()
        }
        return bitmap
    }

    private fun revealTagPresent(): Boolean =
        composeRule
            .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            .fetchSemanticsNodes()
            .isNotEmpty()

    /** Mounts the production ConversationScreen over two cached messages that fit on screen. */
    private fun mountScreen(): MountedScreen {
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
        return MountedScreen(
            view = composeView,
            messageIds = records.map { it.messageIdHex },
            rowKeys = conversation.timeline.map { it.presentationId },
        )
    }

    /** The mounted root and what its first transcript draw must contain. */
    private data class MountedScreen(
        val view: View,
        val messageIds: List<String>,
        val rowKeys: List<String>,
    )

    private companion object {
        val ARGB = Bitmap.Config.ARGB_8888
        const val MAX_FRAMES = 12
    }
}
