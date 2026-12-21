package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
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
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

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
    private val originalTimeZone = TimeZone.getDefault()

    /** Width the mounted screen is held to, unspecified until a test narrows its window. */
    private var hostWidth by mutableStateOf(Dp.Unspecified)

    /** Keeps the message timestamps in the baseline independent of the test host. */
    @Before
    fun pinScreenshotTimeZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    /** Restores the time zone, uninstalls the draw probe and cancels conversation jobs. */
    @After
    fun releaseFixture() {
        TimeZone.setDefault(originalTimeZone)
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

    /**
     * A message link owns a clip layer shaped like its own text. Narrowing the window lays that text out again
     * in the same pass that resizes the transcript, and the transcript must not come out wearing the link's
     * clip: the newest row, far below the link, still paints its text.
     */
    @Test
    fun relaidOutLinkDoesNotClipTheTranscript() {
        composeRule.mainClock.autoAdvance = false
        val fillers = (2..LINK_TRANSCRIPT_ROWS).map { timelineRecord(messageId(it), it.toULong(), "Row $it") }
        val view = mountScreen(listOf(wrappedLinkRecord(messageId(1), 1uL)) + fillers).view
        var revealedFrames = 0
        for (frame in 0 until MAX_FRAMES) {
            if (frame > 0) composeRule.mainClock.advanceTimeByFrame()
            drawRoot(view)
            if (revealTagPresent()) revealedFrames++
            if (revealedFrames == SETTLED_FRAMES) break
        }
        assertTrue("The transcript never settled after its reveal", revealedFrames == SETTLED_FRAMES)

        hostWidth = NARROW_HOST_WIDTH
        repeat(SETTLED_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            drawRoot(view)
        }

        val pixels = drawRoot(view)
        val newest = "Row $LINK_TRANSCRIPT_ROWS"
        val bounds =
            composeRule
                .onAllNodesWithText(newest, useUnmergedTree = true)
                .fetchSemanticsNodes()
                .single()
                .boundsInRoot
        assertTrue("\"$newest\" is laid out at $bounds but its text never painted", distinctColors(pixels, bounds) > 1)
    }

    /**
     * A catch-up page published after the entry committed adds newer rows below the newest one. Stable-key
     * retention would keep the previous newest row at the bottom until the append follow scrolls a frame or two
     * later, so the reader would see the older tail first. The rows must paint at the tail in the frame that
     * inserts them.
     */
    @Test
    fun newerRowsAfterTheCommitPaintAtTheTailInTheFrameThatInsertsThem() {
        var painted: ConversationTranscriptDraw? = null
        ConversationTranscriptDrawProbe.observer = { painted = it }
        composeRule.mainClock.autoAdvance = false
        val history = overflowingHistory()
        val mounted = mountCommittedHistory(history)
        val conversation = checkNotNull(controller)
        val previousNewest = conversation.timeline.last().presentationId
        val tailOffset = checkNotNull(painted?.visibleItemOffsets?.get(previousNewest)) { "No tail painted: $painted" }

        val catchUp =
            (OVERFLOWING_ROWS + 1..OVERFLOWING_ROWS + CATCH_UP_ROWS).map {
                timelineRecord(messageId(it), it.toULong(), "Row $it")
            }
        mounted.subscription.emitWindow(timelinePage(*(history + catchUp).toTypedArray()))
        val expectedNewestId = catchUp.last().messageIdHex
        lateinit var firstUpdatedFrame: Bitmap
        awaitConversationCondition {
            composeRule.mainClock.advanceTimeByFrame()
            firstUpdatedFrame = drawRoot(mounted.view)
            painted?.messageIds?.contains(expectedNewestId) == true
        }
        val newest = conversation.timeline.last().presentationId

        val draw = checkNotNull(painted)
        assertTrue(
            "The frame inserting the catch-up kept the older tail: ${draw.visibleItemOffsets}",
            draw.visibleItemOffsets[newest] == tailOffset,
        )
        // The newest rows are in the lower half. The top edge can still be fading in while they paint.
        val tailTop = firstUpdatedFrame.height / 2
        Bitmap
            .createBitmap(firstUpdatedFrame, 0, tailTop, firstUpdatedFrame.width, firstUpdatedFrame.height - tailTop)
            .captureRoboImage("src/test/snapshots/conversation_catch_up_first_frame.png")
    }

    /** A short catch-up may draw at the tail. A tall message must draw at its beginning from the first update. */
    @Test
    fun tallIncomingRowFirstDrawMatchesItsSettledReadingStart() {
        var painted: ConversationTranscriptDraw? = null
        ConversationTranscriptDrawProbe.observer = { painted = it }
        composeRule.mainClock.autoAdvance = false
        val history = overflowingHistory()
        val mounted = mountCommittedHistory(history)
        val previousNewest = checkNotNull(controller).timeline.last().presentationId
        val tailOffset = checkNotNull(painted?.visibleItemOffsets?.get(previousNewest))
        val row = OVERFLOWING_ROWS + 1
        val body = (1..TALL_MESSAGE_LINES).joinToString("\n") { "Incoming line $it" }
        val incoming = timelineRecord(messageId(row), row.toULong(), body)
        mounted.subscription.emitWindow(timelinePage(*(history + incoming).toTypedArray()))

        awaitConversationCondition {
            composeRule.mainClock.advanceTimeByFrame()
            drawRoot(mounted.view)
            painted?.messageIds?.contains(incoming.messageIdHex) == true
        }
        val newest = checkNotNull(controller).timeline.last().presentationId
        val firstOffset = painted?.visibleItemOffsets?.get(newest)
        repeat(MAX_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            drawRoot(mounted.view)
        }
        val settledOffset = checkNotNull(painted?.visibleItemOffsets?.get(newest))
        assertTrue("The long message must settle at its reading start", settledOffset != tailOffset)
        assertTrue(
            "The first frame placed the tall row at $firstOffset. Its reading start is at $settledOffset.",
            firstOffset == settledOffset,
        )
    }

    /** Mounts a transcript at its settled tail and draws through the composition-time reveal. */
    private fun mountCommittedHistory(history: List<TimelineMessageRecordFfi>): MountedScreen {
        val mounted = mountScreen(history)
        var revealedFrames = 0
        for (frame in 0 until MAX_FRAMES) {
            if (frame > 0) composeRule.mainClock.advanceTimeByFrame()
            drawRoot(mounted.view)
            if (revealTagPresent()) revealedFrames++
            if (revealedFrames == SETTLED_FRAMES) break
        }
        assertTrue("The transcript never settled after its reveal", revealedFrames == SETTLED_FRAMES)
        return mounted
    }

    /** History long enough for the previous newest row to remain visible when newer messages are inserted. */
    private fun overflowingHistory(): List<TimelineMessageRecordFfi> =
        (1..OVERFLOWING_ROWS).map { row ->
            timelineRecord(messageId(row), row.toULong(), "Row $row")
        }

    /** Counts the colors inside [bounds], more than one once text has painted over its bubble. */
    private fun distinctColors(
        pixels: Bitmap,
        bounds: Rect,
    ): Int {
        val colors = mutableSetOf<Int>()
        for (y in bounds.top.toInt() until bounds.bottom.toInt()) {
            for (x in bounds.left.toInt() until bounds.right.toInt()) colors += pixels.getPixel(x, y)
        }
        return colors.size
    }

    /** A 64-character message id unique to [row]. */
    private fun messageId(row: Int): String = "%02x".format(row).repeat(MESSAGE_ID_BYTES)

    /** A received message whose only link is too long for one line of its bubble. */
    private fun wrappedLinkRecord(
        messageId: String,
        timelineAt: ULong,
    ): TimelineMessageRecordFfi {
        val url = "https://example.com/" + "a-long-path-segment/".repeat(LINK_SEGMENTS)
        val tail = " and a few more words"
        return timelineRecord(messageId, timelineAt, url + tail).copy(
            contentTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blocks =
                        listOf(
                            MarkdownBlockFfi.Paragraph(
                                listOf(
                                    autolinkFixture(
                                        url,
                                        MarkdownAutolinkKindFfi.URI,
                                        MarkdownLinkDestinationKindFfi.WEB,
                                    ),
                                    MarkdownInlineFfi.Text(tail),
                                ),
                            ),
                        ),
                    blankLinesBefore = ByteArray(0),
                ),
        )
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

    /** Mounts the production ConversationScreen over [records], by default two cached messages that fit. */
    private fun mountScreen(
        records: List<TimelineMessageRecordFfi> =
            listOf(
                timelineRecord("b1".repeat(32), 1uL, "First message"),
                timelineRecord("b2".repeat(32), 2uL, "Second message"),
            ),
    ): MountedScreen {
        val group = conversationTimelineTestGroup()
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
        // The roster read lands on its own and swaps the composer, which moves the transcript. Waiting for it keeps
        // that move out of the frames this test compares.
        awaitConversationCondition {
            conversation.timeline.size == records.size &&
                conversation.hasPublishedAuthoritativeTimeline &&
                conversation.membersVerified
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
                Box(Modifier.width(hostWidth)) {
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
        return MountedScreen(
            view = composeView,
            messageIds = records.map { it.messageIdHex },
            rowKeys = conversation.timeline.map { it.presentationId },
            subscription = subscription,
        )
    }

    /** The mounted root and what its first transcript draw must contain. */
    private data class MountedScreen(
        val view: View,
        val messageIds: List<String>,
        val rowKeys: List<String>,
        val subscription: ScriptedConversationTimelineSubscription,
    )

    private companion object {
        val ARGB = Bitmap.Config.ARGB_8888
        const val MAX_FRAMES = 12
        const val SETTLED_FRAMES = 3
        const val MESSAGE_ID_BYTES = 32
        const val LINK_SEGMENTS = 4

        /** Enough rows to overflow the viewport, so stable-key retention can hide a newer row below the tail. */
        const val OVERFLOWING_ROWS = 30
        const val CATCH_UP_ROWS = 2
        const val TALL_MESSAGE_LINES = 60

        /**
         * Few enough rows that the transcript stays shorter than its viewport at both widths. No scroll edge
         * then changes with the resize, so the link's layer is the only one updating beside the transcript's.
         */
        const val LINK_TRANSCRIPT_ROWS = 3
        val NARROW_HOST_WIDTH = 320.dp
    }
}
