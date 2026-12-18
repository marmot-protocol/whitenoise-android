package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Measure actual glyphs. A helper-only test cannot catch a disconnected alpha in the review composer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceReviewLabelRenderingTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun timerAndSendingFadeThroughBlackOnSendAndRejection() {
        val sending = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(
                LocalSystemAnimationsEnabled provides true,
                LocalContentColor provides Color.White,
            ) {
                Box(Modifier.size(150.dp, 40.dp).background(Color.Black).testTag("labels")) {
                    VoiceReviewTime(12_000, sending.value)
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(peak() > 0.8f)
        for (target in listOf(true, false)) {
            rule.runOnIdle {
                sending.value = target
                Snapshot.sendApplyNotifications()
            }
            val frames =
                List(20) {
                    rule.mainClock.advanceTimeByFrame()
                    peak()
                }
            // Sampled at 16 ms, a frame need not land exactly on the fully transparent midpoint.
            assertTrue("no clear handoff $frames", frames.min() < 0.3f)
            assertTrue("new label missing $frames", frames.last() > 0.8f)
        }
    }

    /** Both labels use white on black, so even one fully visible glyph raises the peak. */
    private fun peak(): Float {
        val pixels = rule.onNodeWithTag("labels").captureToImage().toPixelMap()
        return (0 until pixels.height).maxOf { y -> (0 until pixels.width).maxOf { x -> pixels[x, y].red } }
    }
}
