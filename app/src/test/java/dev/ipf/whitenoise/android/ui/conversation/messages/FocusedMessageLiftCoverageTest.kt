package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The source stays drawn while the compact preview is pending and only one picture travels in either direction. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FocusedMessageLiftCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    private var previewReady by mutableStateOf(false)
    private var sourceTop by mutableStateOf(220.dp)
    private lateinit var surface: PopupSurfaceMotion
    private lateinit var source: FocusedMessageSource
    private lateinit var lift: FocusedMessageLift
    private lateinit var handoff: () -> Unit

    /** Sample the drawn pixels at the source, on the way to the menu, at rest, and on the way back. */
    @Test
    fun theClockMovesOnePictureBetweenTheSourceAndThePreview() {
        mountLift()
        val original = pictureBounds()
        assertEquals(IntRect(28, 220, 88, 250), original)

        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals("a delayed preview leaves the source in place", original, pictureBounds())

        composeRule.runOnIdle { sourceTop = 208.dp }
        composeRule.mainClock.advanceTimeByFrame()
        val reflowed = pictureBounds()
        assertEquals("the source can move while the preview prepares", IntRect(28, 208, 88, 238), reflowed)

        composeRule.runOnIdle { previewReady = true }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("the handoff starts at the current source", reflowed, pictureBounds())
        composeRule.mainClock.advanceTimeBy(96)
        val opening = pictureBounds()
        assertTrue("horizontal lift drew at ${opening.left}", opening.left in 29..159)
        assertTrue("vertical lift drew at ${opening.top}", opening.top in 61..207)
        repeat(6) {
            composeRule.mainClock.advanceTimeByFrame()
            pictureBounds()
        }

        composeRule.mainClock.advanceTimeBy(500)
        val resting = pictureBounds()
        assertEquals(IntRect(160, 60, 220, 90), resting)

        composeRule.runOnIdle { sourceTop = 180.dp }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { surface.dismiss() }
        composeRule.mainClock.advanceTimeBy(80)
        val returning = pictureBounds()
        assertTrue("return drew at ${returning.left}", returning.left in 29..159)
        assertTrue("return drew at ${returning.top}", returning.top in 61..179)

        composeRule.runOnIdle {
            sourceTop = 128.dp
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        val steered = pictureBounds()
        composeRule.runOnIdle {
            val remaining = surface.presence.value
            val targetTop = 128f - 68f * remaining
            assertTrue("the row moved during the return", remaining > 0f && remaining < 1f)
            assertEquals("the flying picture aims at the current row", targetTop, steered.top.toFloat(), 2f)
        }
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(IntRect(28, 128, 88, 158), pictureBounds())
    }

    /** The production popup keeps its backdrop clear and commands inert while waiting for the preview. */
    @Test
    fun outsideTapCanDismissBeforeThePreviewIsReady() {
        val backdrop = FocusedMessageBackdrop()
        var dismissals = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalFocusedMessageBackdrop provides backdrop,
                ) {
                    FocusedMessageActions(
                        sourceBounds = IntRect(20, 200, 80, 230),
                        touchY = null,
                        mine = false,
                        actions = listOf(replyAction()),
                        quickReactions = emptyList(),
                        canReact = false,
                        selectedReactions = emptySet(),
                        previewDescription = "Fixture bubble",
                        previewReady = false,
                        preview = { Box(Modifier.size(60.dp, 30.dp)) },
                        onReact = {},
                        onMoreReactions = {},
                        onDismiss = { dismissals++ },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(0f, backdrop.presence, 0f) }
        composeRule.onNodeWithText("Reply").assertDoesNotExist()
        composeRule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).performTouchInput { click(Offset(10f, 20f)) }
        composeRule.runOnIdle { assertEquals(1, dismissals) }
    }

    /** Reduced motion snaps at both ends and still returns a drawn source to the transcript. */
    @Test
    fun reducedMotionSnapsToTheMenuAndReturnsToTheSource() {
        var dismissed = false
        mountLift(motionEnabled = false, onDismiss = { dismissed = true })
        val original = pictureBounds()
        openSettledPreview()
        assertEquals(IntRect(160, 60, 220, 90), pictureBounds())
        composeRule.runOnIdle { surface.dismiss() }
        val fixture = composeRule.onNodeWithTag("lift-fixture")
        composeRule.waitUntil {
            fixture.captureToImage()
            dismissed
        }
        composeRule.runOnIdle {
            assertTrue("the reduced-motion return draws its aligned handoff", lift.clearLandingPicture)
        }
        assertEquals(original, pictureBounds())
    }

    /** The last return frames keep one picture even if the transcript reflows during handoff. */
    @Test
    fun aMovedRowWaitsForThePopupToDrawAtItsNewPosition() {
        var dismissed = false
        mountLift(onDismiss = { dismissed = true })
        val original = pictureBounds()
        val moved = IntRect(28, 168, 88, 198)
        val movedDuringClear = IntRect(28, 144, 88, 174)
        var movedAfterRelease = false
        openSettledPreview()
        assertEquals(IntRect(160, 60, 220, 90), pictureBounds())

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            surface.dismiss()
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeUntil(timeoutMillis = 500) { surface.presence.value <= 0f }
        composeRule.runOnIdle {
            assertFalse("dismissal waits for the return frame's handoff", dismissed)
            sourceTop = 168.dp
            Snapshot.sendApplyNotifications()
        }
        repeat(10) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnIdle {
                if (lift.clearLandingPicture && !dismissed && !movedAfterRelease) {
                    assertNull("a clearing popup must release the transcript's position guard", source.landing)
                    movedAfterRelease = true
                    sourceTop = 144.dp
                    Snapshot.sendApplyNotifications()
                }
            }
            val visible = pictureBounds()
            assertTrue(
                "the return draws one picture at a sampled row position",
                visible == original || visible == moved || visible == movedDuringClear,
            )
        }
        composeRule.runOnIdle {
            assertTrue("the row moved after the clear request and before dismissal completed", movedAfterRelease)
            assertTrue("the aligned handoff completes before the timeout", dismissed && lift.clearLandingPicture)
        }
        composeRule.mainClock.autoAdvance = true
        assertEquals(movedDuringClear, pictureBounds())
    }

    /** Handing off to an overlay skips the return flight so the lifted copy never flies back to the transcript. */
    @Test
    fun overlayHandoffSkipsReturnFlightAndRestoresTranscriptImmediately() {
        var dismissals = 0
        mountLift(onDismiss = { dismissals++ })
        val original = pictureBounds()
        openSettledPreview()
        assertEquals(IntRect(160, 60, 220, 90), pictureBounds())

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            handoff()
            surface.dismiss() // A late outside tap cannot start a second exit.
            Snapshot.sendApplyNotifications()
        }
        repeat(18) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            assertEquals(
                "overlay handoff must keep the row at its source with no return flight",
                original,
                pictureBounds(),
            )
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertTrue("overlay handoff restores transcript ownership immediately", source.drawnInTranscript)
        assertEquals("overlay handoff completes once without waiting on return landing", 1, dismissals)
    }

    /** A text bubble keeps its transcript width in the focused overlay so text never widens or reflows. */
    @Test
    fun textPreviewKeepsSourceWidthAndCompactingHeightUsesRoundedFadeThrough() {
        var capturedSource: FocusedMessageSource? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    val press = remember { MessageBubblePressState() }
                    val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = false, mine = false)
                    capturedSource = capture.source
                    Box(Modifier.size(360.dp, 640.dp)) {
                        Box(
                            Modifier
                                .offset(x = 40.dp, y = 260.dp)
                                .size(220.dp, 160.dp)
                                .then(capture.anchorModifier)
                                .background(Color.Magenta),
                        )
                        FocusedMessageActions(
                            sourceBounds = IntRect(40, 260, 260, 420),
                            touchY = 340f,
                            mine = false,
                            actions = listOf(replyAction()),
                            quickReactions = listOf("👍", "❤️"),
                            canReact = true,
                            selectedReactions = emptySet(),
                            previewDescription = "Compacting message",
                            previewReady = true,
                            liftSource = capture.source,
                            preview = {
                                Box(
                                    Modifier
                                        .size(320.dp, 84.dp)
                                        .background(Color.Blue),
                                )
                            },
                            onReact = {},
                            onMoreReactions = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val sourceWidth = checkNotNull(capturedSource?.bounds()).full.width
        val previewWidth =
            composeRule
                .onNodeWithTag("message-actions-preview")
                .fetchSemanticsNode()
                .size.width
                .toFloat()
        assertEquals("source width should be 220px at mdpi", 220f, sourceWidth, 1f)
        assertEquals(
            "preview must match transcript bubble width instead of expanding to rail width",
            220f,
            previewWidth,
            1f,
        )
    }

    /** A height-compacting text lift fades through cleanly with rounded clipping and zero overlap. */
    @Test
    fun compactingHeightLiftFadesThroughWithoutHardSnap() {
        val measuredLift = mountCompactingSourceLift()
        val destination =
            androidx.compose.ui.geometry
                .Rect(16f, 120f, 216f, 200f)
        measuredLift.target = destination
        measuredLift.present()

        val early = measuredLift.frame(destination, 0.4f)
        assertTrue("compacting text lift enables rounded clipping", early.roundClip)
        assertFalse("travel frame still draws transcript source inside one shell", early.showPreview)
        assertEquals("travel frame keeps source at full opacity without blinking", 1f, early.opacity, 0.01f)
        assertEquals("preview does not draw before bounds approach target size", 0f, early.previewBlend, 0.01f)
        assertTrue("travel frame compacts smoothly toward target height", early.bounds.height in 81f..159f)
        assertTrue("travel frame engages bottom feather during compaction", early.compactTravel > 0f)

        val stillMoving = measuredLift.frame(destination, 0.8f)
        assertTrue(
            "compaction continues smoothly at p=0.8 instead of slamming shut early (${stillMoving.bounds.height})",
            stillMoving.bounds.height > destination.height + 5f,
        )
        assertEquals("preview never overlaps while bounds are still moving", 0f, stillMoving.previewBlend, 0.01f)

        val handoff = measuredLift.frame(destination, 0.95f)
        assertEquals("bounds reach target size before preview blends in", destination, handoff.bounds)
        assertEquals("shell stays at full opacity during handoff", 1f, handoff.opacity, 0.01f)
        assertTrue("handoff blends preview in smoothly (${handoff.previewBlend})", handoff.previewBlend in 0.2f..0.8f)

        val settled = measuredLift.frame(destination, 1f)
        assertTrue("settled frame shows preview at full opacity", settled.showPreview && settled.opacity == 1f)
        assertNoCompactionOverlap(measuredLift, destination, "entry")

        measuredLift.dismiss(1f)
        assertNoCompactionOverlap(measuredLift, destination, "exit")
        val exitBlend = measuredLift.frame(destination, 0.95f)
        assertEquals("exit blends preview out at exact target bounds", destination, exitBlend.bounds)
        assertTrue(
            "exit blends preview out smoothly (${exitBlend.previewBlend})",
            exitBlend.previewBlend in 0.2f..0.8f,
        )
        val exitExpand = measuredLift.frame(destination, 0.4f)
        assertEquals("exit expansion drops preview before growing bounds", 0f, exitExpand.previewBlend, 0.01f)
        assertEquals("exit expansion keeps source at full opacity", 1f, exitExpand.opacity, 0.01f)
        assertTrue("exit expands smoothly back toward tall source", exitExpand.bounds.height in 81f..159f)
        assertChromeLockedToBubbleEdges(measuredLift, destination)
    }

    /** Proves reaction rail and action panel track the live bubble's visible edges without overlap. */
    private fun assertChromeLockedToBubbleEdges(
        lift: FocusedMessageLift,
        destination: androidx.compose.ui.geometry.Rect,
    ) {
        for (step in 0..100) {
            val p = step / 100f
            val frame = lift.frame(destination, p)
            val above = focusedChromeEdgeOffset(lift, destination, p, mine = false, aboveBubble = true)
            val below = focusedChromeEdgeOffset(lift, destination, p, mine = false, aboveBubble = false)
            val expectedTop = maxOf(frame.bounds.top, frame.clip.top) - destination.top
            val expectedBottom = minOf(frame.bounds.bottom, frame.clip.bottom) - destination.bottom
            assertEquals("top chrome stays locked to bubble top at p=$p", expectedTop, above.y, 0.01f)
            assertEquals("bottom chrome stays locked to bubble bottom at p=$p", expectedBottom, below.y, 0.01f)
        }
        val settledAbove = focusedChromeEdgeOffset(lift, destination, 1f, mine = false, aboveBubble = true)
        val settledBelow = focusedChromeEdgeOffset(lift, destination, 1f, mine = false, aboveBubble = false)
        assertEquals(Offset.Zero, settledAbove)
        assertEquals(Offset.Zero, settledBelow)
    }

    /** RTL mirrors physical horizontal edge locking for compacting bubbles to match pivot and placement. */
    @Test
    fun rtlCompactingEdgeOffsetMirrorsToPhysicalBubbleEdge() {
        val measuredLift = mountCompactingSourceLift()
        // Source is 200px wide (x=20..220); destination compacts horizontally to 140px (x=16..156).
        val destination =
            androidx.compose.ui.geometry
                .Rect(16f, 120f, 156f, 200f)
        measuredLift.target = destination
        measuredLift.present()

        val p = 0.4f
        val frame = measuredLift.frame(destination, p)
        val liveLeft = maxOf(frame.bounds.left, frame.clip.left)
        val liveRight = minOf(frame.bounds.right, frame.clip.right)
        val leftDelta = liveLeft - destination.left
        val rightDelta = liveRight - destination.right
        assertTrue(
            "width compaction must separate left ($leftDelta) and right ($rightDelta) edge deltas",
            kotlin.math.abs(rightDelta - leftDelta) > 10f,
        )

        val ltrMine = focusedChromeEdgeOffset(measuredLift, destination, p, true, true, LayoutDirection.Ltr)
        val ltrOther = focusedChromeEdgeOffset(measuredLift, destination, p, false, true, LayoutDirection.Ltr)
        val rtlMine = focusedChromeEdgeOffset(measuredLift, destination, p, true, true, LayoutDirection.Rtl)
        val rtlOther = focusedChromeEdgeOffset(measuredLift, destination, p, false, true, LayoutDirection.Rtl)

        assertEquals("LTR outgoing bubble locks to physical right edge", rightDelta, ltrMine.x, 0.01f)
        assertEquals("LTR incoming bubble locks to physical left edge", leftDelta, ltrOther.x, 0.01f)
        assertEquals("RTL outgoing bubble mirrors to physical left edge", leftDelta, rtlMine.x, 0.01f)
        assertEquals("RTL incoming bubble mirrors to physical right edge", rightDelta, rtlOther.x, 0.01f)
    }

    /** Mounts a tall text source fixture and captures its screen bounds for compaction assertions. */
    private fun mountCompactingSourceLift(): FocusedMessageLift {
        var openCapture: FocusedMessageSource? = null
        var openLift: FocusedMessageLift? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                val press = remember { MessageBubblePressState() }
                val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = false, mine = false)
                openCapture = capture.source
                openLift = remember(capture.source) { FocusedMessageLift(capture.source, motionEnabled = true) }
                Box(Modifier.size(300.dp, 400.dp).testTag("compacting-source-box")) {
                    Box(
                        Modifier
                            .offset(x = 20.dp, y = 180.dp)
                            .size(200.dp, 160.dp)
                            .then(capture.anchorModifier)
                            .background(Color.Magenta),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("compacting-source-box").captureToImage()
        checkNotNull(openCapture)
        return checkNotNull(openLift)
    }

    /** Sweeps 0..1 progress to prove preview blend never overlaps while shell bounds are still changing. */
    private fun assertNoCompactionOverlap(
        lift: FocusedMessageLift,
        destination: androidx.compose.ui.geometry.Rect,
        phase: String,
    ) {
        for (step in 0..100) {
            val frame = lift.frame(destination, step / 100f)
            assertTrue(
                "$phase preview must not blend while bounds differ from target (p=${step / 100f})",
                frame.previewBlend == 0f || frame.bounds == destination,
            )
        }
    }

    /** Let the popup's first real draw hand off ownership before sampling a settled menu. */
    private fun openSettledPreview() {
        composeRule.runOnIdle { previewReady = true }
        val fixture = composeRule.onNodeWithTag("lift-fixture")
        composeRule.waitUntil {
            fixture.captureToImage()
            !source.drawnInTranscript
        }
        composeRule.waitForIdle()
    }

    private fun replyAction(): FocusedMessageAction =
        FocusedMessageAction(
            label = "Reply",
            supportingLabel = null,
            enabled = true,
            destructive = false,
            icon = {},
            onClick = { error("A command must not run while its preview is pending") },
        )

    private fun mountLift(
        motionEnabled: Boolean = true,
        onDismiss: () -> Unit = {},
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides motionEnabled) {
                val press = remember { MessageBubblePressState() }
                val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = false, mine = false)
                source = checkNotNull(capture.source)
                lift = remember(capture.source) { FocusedMessageLift(capture.source, motionEnabled) }
                surface = rememberFocusedMessagePopupMotion(lift, onDismiss = onDismiss)
                handoff = rememberFocusedEditHandoff(lift, surface, onDismiss)
                PrepareFocusedLift(lift, stackVisible = previewReady, hasPreview = true)
                Box(Modifier.size(240.dp, 280.dp).background(Color.Black).testTag("lift-fixture")) {
                    Box(
                        Modifier
                            .offset(x = 28.dp, y = sourceTop)
                            .size(60.dp, 30.dp)
                            .then(capture.anchorModifier)
                            .background(Color.Magenta),
                    ) {
                        Box(Modifier.offset(x = 6.dp, y = 8.dp).size(8.dp).background(Color.Cyan))
                    }
                    if (surface.visible) {
                        Box(
                            Modifier
                                .offset(x = 160.dp, y = 60.dp)
                                .size(60.dp, 30.dp)
                                .focusedLiftPreview(lift, surface.presence)
                                .background(Color.Magenta),
                        ) {
                            Box(Modifier.offset(x = 46.dp, y = 8.dp).size(8.dp).background(Color.Yellow))
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun pictureBounds(): IntRect {
        val pixels = composeRule.onNodeWithTag("lift-fixture").captureToImage().toPixelMap()
        var left = pixels.width
        var top = pixels.height
        var right = 0
        var bottom = 0
        var drawnPixels = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val color = pixels[x, y]
                if (color.red < 0.95f || color.blue < 0.95f || color.green > 0.05f) continue
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
                drawnPixels++
            }
        }
        // Fractional translation changes the number of fully saturated edge pixels.
        assertTrue("the frame draws one visible message ($drawnPixels pixels)", drawnPixels in 1_500..1_800)
        assertTrue("one message width occupies the frame", right - left in 57..61)
        assertTrue("one message height occupies the frame", bottom - top in 27..31)
        val hasSourceInk = pixels[left + 10, top + 12].green > 0.15f
        val hasPreviewInk = pixels[left + 50, top + 12].green > 0.15f
        assertTrue("the source and compact layouts never overlap", hasSourceInk xor hasPreviewInk)
        return IntRect(left, top, right, bottom)
    }
}
