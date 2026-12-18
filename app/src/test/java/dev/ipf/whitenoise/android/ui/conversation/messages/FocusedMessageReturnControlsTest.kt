package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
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

/** The chat backdrop follows the popup picture when the two windows draw on different frames. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FocusedMessageReturnControlsTest {
    @get:Rule val rule = createComposeRule()

    private val backdrop = FocusedMessageBackdrop()
    private val host = mutableFloatStateOf(1f)
    private val popup = mutableFloatStateOf(1f)
    private lateinit var lift: FocusedMessageLift
    private lateinit var scope: CoroutineScope
    private var rowVisible by mutableStateOf(true)
    private var drawPreview by mutableStateOf(true)

    /** A row can return to A while the popup still shows the intervening location B. */
    @Test
    fun returnToAnEarlierPositionWaitsForThePopupToRepaintIt() {
        val rect = Rect(16f, 60f, 140f, 100f)
        val a = FocusedMessageSourceBounds(rect, rect)
        val b = FocusedMessageSourceBounds(rect, rect.copy(top = 75f))
        val landing = FocusedMessageLanding(a)
        landing.acknowledge(a)
        landing.present(a)
        assertTrue(landing.canReveal(a))
        assertFalse(landing.canReveal(b))
        landing.acknowledge(b)
        assertFalse(landing.canReveal(a))
        landing.present(b)
        landing.acknowledge(a)
        assertFalse(landing.canReveal(a))
        landing.present(a)
        assertTrue(landing.canReveal(a))
    }

    /** The transition clock can reach full presence while the popup is still preparing its first draw. */
    @Test
    fun animatedEntryWaitsForThePopupDraw() = checkDelayedPreview(motionEnabled = true)

    /** Reduced motion starts at full presence and still needs a visible replacement for the source. */
    @Test
    fun reducedMotionEntryWaitsForThePopupDraw() = checkDelayedPreview(motionEnabled = false)

    /** A group event has a preview without a captured source, so its first transparent draw cannot dim the chat. */
    @Test
    fun summaryPreviewWaitsForVisibleContent() {
        val summary = FocusedMessageLift(source = null, motionEnabled = true)
        val target = Rect(0f, 0f, 120f, 30f)
        summary.present(hasPreview = true)
        summary.onPreviewDrawn(summary.frame(target, 0f), 0f)
        assertFalse(summary.backdropReady)
        summary.onPreviewDrawn(summary.frame(target, 0.1f), 0.1f)
        assertTrue(summary.backdropReady)
    }

    /** Keep layout and presence ready while withholding only the drawing of the preview. */
    private fun checkDelayedPreview(motionEnabled: Boolean) {
        drawPreview = false
        mount(motionEnabled)
        rule.runOnIdle {
            assertTrue(lift.ready && lift.target != null)
            assertTrue(checkNotNull(lift.source).drawnInTranscript)
            assertEquals("The source stays readable", 0f, backdrop.presence, 0f)
            drawPreview = true
        }
        drawFrame()
        rule.runOnIdle {
            assertTrue(checkNotNull(lift.source).lifted)
            assertEquals("The preview takes over", 1f, backdrop.presence, 0f)
        }
    }

    /** The activity finishes first, while the popup repeats a frame with 20% of its travel left. */
    @Test
    fun returnKeepsTheBackdropUntilThePopupLands() {
        mount()
        rule.runOnIdle {
            lift.dismiss(1f)
            host.floatValue = 0.2f
            popup.floatValue = 0.2f
        }
        drawFrame()
        rule.runOnIdle {
            assertEquals(0.2f, backdrop.presence, 0.001f)
            host.floatValue = 0f
            scope.launch { lift.awaitTranscriptDraw() }
        }
        drawFrame()
        rule.runOnIdle {
            assertEquals("Stale popup must keep the backdrop", 0.2f, backdrop.presence, 0.001f)
            popup.floatValue = 0f
        }
        repeat(8) { drawFrame() }
        rule.runOnIdle {
            assertTrue("The landing handoff completed", lift.clearLandingPicture)
            assertEquals("The transcript can sharpen", 0f, backdrop.presence, 0f)
        }
    }

    /** A row can disappear with the landing wait already suspended on the popup draw. */
    @Test
    fun losingTheLandingRowReleasesTheBackdrop() {
        mount()
        rule.runOnIdle {
            lift.dismiss(1f)
            host.floatValue = 0f
            popup.floatValue = 0f
            drawPreview = false
            checkNotNull(lift.source).bounds() ?: error("The row must be attached when the landing wait starts")
            scope.launch(start = CoroutineStart.UNDISPATCHED) { lift.awaitTranscriptDraw() }
        }
        drawFrame()
        rule.runOnIdle {
            assertEquals(1f, backdrop.presence, 0f)
            rowVisible = false
        }
        repeat(3) { drawFrame() }
        rule.runOnIdle {
            assertTrue(lift.clearLandingPicture)
            val source = checkNotNull(lift.source)
            assertNull(source.landing)
            assertFalse(source.lifted)
            assertEquals(0f, backdrop.presence, 0f)
        }
    }

    /** A row can also detach after dismissal begins and before the landing wait starts. */
    @Test
    fun landingRowDetachedBeforeTheWaitReleasesTheBackdrop() {
        mount()
        rule.runOnIdle {
            assertTrue(checkNotNull(lift.source).bounds() != null)
            lift.dismiss(1f)
            host.floatValue = 0f
            popup.floatValue = 0f
            drawPreview = false
            rowVisible = false
        }
        repeat(3) { drawFrame() }
        rule.runOnIdle {
            val source = checkNotNull(lift.source)
            assertNull(source.bounds())
            assertEquals(1f, backdrop.presence, 0f)
            scope.launch(start = CoroutineStart.UNDISPATCHED) { lift.awaitTranscriptDraw() }
            assertTrue(lift.clearLandingPicture)
            assertNull(source.landing)
            assertFalse(source.lifted)
            assertEquals(0f, backdrop.presence, 0f)
        }
    }

    /** A motion-disabled return uses the original immediate transition. */
    @Test
    fun reducedMotionDoesNotRetainTheBackdrop() {
        mount(motionEnabled = false)
        rule.runOnIdle {
            lift.dismiss(1f)
            host.floatValue = 0f
            assertEquals(0f, backdrop.presence, 0f)
        }
    }

    /** Mount a measured source and preview with independently advanced host and popup draw states. */
    private fun mount(motionEnabled: Boolean = true) {
        rule.setContent {
            CompositionLocalProvider(LocalFocusedMessageBackdrop provides backdrop) {
                val press = remember { MessageBubblePressState() }
                val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = false, mine = false)
                lift = remember(capture.source) { FocusedMessageLift(capture.source, motionEnabled) }
                scope = rememberCoroutineScope()
                FocusedMessageBackdropLease(lift, host)
                Box(Modifier.size(240.dp, 280.dp).background(Color.Black).testTag("return-fixture")) {
                    if (rowVisible) {
                        Box(
                            Modifier
                                .offset(28.dp, 210.dp)
                                .size(60.dp, 30.dp)
                                .then(capture.anchorModifier)
                                .background(Color.Magenta),
                        )
                    }
                    Box(
                        Modifier
                            .offset(160.dp, 60.dp)
                            .size(60.dp, 30.dp)
                            .drawWithContent { if (drawPreview) drawContent() }
                            .focusedLiftPreview(lift, popup)
                            .background(Color.Magenta),
                    )
                }
            }
        }
        rule.onNodeWithTag("return-fixture").captureToImage()
        rule.runOnIdle {
            assertTrue(checkNotNull(lift.source).canTravel)
            lift.present()
        }
        rule.mainClock.autoAdvance = false
        drawFrame()
    }

    /** Force an actual preview draw so a state write alone cannot acknowledge the landing. */
    private fun drawFrame() {
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("return-fixture").captureToImage()
    }
}
