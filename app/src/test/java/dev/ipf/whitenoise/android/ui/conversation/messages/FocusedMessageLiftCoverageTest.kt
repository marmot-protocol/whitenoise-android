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
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(IntRect(28, 180, 88, 210), pictureBounds())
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
        mountLift(motionEnabled = false)
        val original = pictureBounds()
        composeRule.runOnIdle { previewReady = true }
        assertEquals(IntRect(160, 60, 220, 90), pictureBounds())
        composeRule.runOnIdle { surface.dismiss() }
        assertEquals(original, pictureBounds())
    }

    /** A reflow between the return and the transcript draw requires a fresh popup picture. */
    @Test
    fun aMovedRowWaitsForThePopupToDrawAtItsNewPosition() {
        val original = Rect(28f, 180f, 88f, 210f).let { FocusedMessageSourceBounds(it, it) }
        val moved = Rect(28f, 220f, 88f, 250f).let { FocusedMessageSourceBounds(it, it) }
        val landing = FocusedMessageLanding(original)

        assertFalse(landing.canReveal(original))
        landing.acknowledge(original)
        landing.present(original)
        assertFalse("the old popup drawing must not reveal the moved row", landing.canReveal(moved))
        assertEquals(moved, landing.bounds)
        landing.acknowledge(moved)
        assertFalse("a draw alone does not mean the popup reached the screen", landing.canReveal(moved))
        landing.present(checkNotNull(landing.drawnBounds))
        assertTrue(landing.canReveal(moved))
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

    private fun mountLift(motionEnabled: Boolean = true) {
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides motionEnabled) {
                val press = remember { MessageBubblePressState() }
                val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = false, mine = false)
                val lift = remember(capture.source) { FocusedMessageLift(capture.source, motionEnabled) }
                surface = rememberFocusedMessagePopupMotion(lift, onDismiss = {})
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
        assertTrue("the frame draws one visible message ($drawnPixels pixels)", drawnPixels in 1_650..1_800)
        assertTrue("one picture occupies the frame", (right - left) * (bottom - top) <= 60 * 30)
        val hasSourceInk = pixels[left + 10, top + 12].green > 0.15f
        val hasPreviewInk = pixels[left + 50, top + 12].green > 0.15f
        assertTrue("the source and compact layouts never overlap", hasSourceInk xor hasPreviewInk)
        return IntRect(left, top, right, bottom)
    }
}
