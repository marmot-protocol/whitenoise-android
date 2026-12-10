package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual fullscreen windows without measured origins still retain one complete exit. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class FullscreenFallbackMotionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun missingOriginRetainsExitBeforeCompletingOnce() = exercise(animate = true, replace = false)

    @Test fun replacementOwnerCancelsTheAcceptedExit() = exercise(animate = true, replace = true)

    @Test fun reducedMotionCompletesWithoutWaitingForTheExit() = exercise(animate = false, replace = false)

    @Test fun disablingMotionDuringExitCompletesTheAcceptedRequest() {
        val motion = mutableStateOf(true)
        var completions = 0
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion.value) {
                    MeasuredPlaybackDialog(origin = null, onDismissRequest = { completions++ }) {
                        TextButton(onClick = dismiss) { Text("Close fullscreen") }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Close fullscreen").performClick()
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle {
            assertEquals(0, completions)
            motion.value = false
        }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertEquals(1, completions) }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle { assertEquals(1, completions) }
    }

    @Test fun sourceContourWithNoPageContoursFallsBackToFadeInsteadOfPopping() {
        var completions = 0
        val sourceBounds = Rect(20f, 100f, 180f, 156f)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    MeasuredPlaybackDialog(
                        origin = sourceBounds,
                        sourceContour =
                            SettingsContour(
                                bounds = sourceBounds,
                                corners = RoundRect(sourceBounds, 20f, 20f),
                                viewport = sourceBounds,
                                color = Color.White,
                                width = 1f,
                            ),
                        onDismissRequest = { completions++ },
                    ) {
                        TextButton(onClick = dismiss) { Text("Close contour fallback") }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(48)
        val earlyBitmap = rule.onNodeWithText("Close contour fallback").captureToImage().asAndroidBitmap()
        val earlyPeak = peakVisibleIntensity(earlyBitmap)
        rule.mainClock.advanceTimeBy(400)
        rule.waitForIdle()
        val settledBitmap = rule.onNodeWithText("Close contour fallback").captureToImage().asAndroidBitmap()
        val settledPeak = peakVisibleIntensity(settledBitmap)
        assertTrue(
            "Contour fallback must fade in from partial opacity (early=$earlyPeak, settled=$settledPeak)",
            earlyPeak in 1 until (settledPeak - 10),
        )
        rule.onNodeWithText("Close contour fallback").performClick()
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle { assertEquals(0, completions) }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertEquals(1, completions) }
    }

    private fun peakVisibleIntensity(bitmap: Bitmap): Int {
        var peak = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = AndroidColor.alpha(pixel)
                val rgb = maxOf(AndroidColor.red(pixel), AndroidColor.green(pixel), AndroidColor.blue(pixel))
                val effective = (rgb * alpha) / 255
                if (effective > peak) peak = effective
            }
        }
        return peak
    }

    private fun exercise(
        animate: Boolean,
        replace: Boolean,
    ) {
        val owner = mutableStateOf(0)
        var completions = 0
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides animate) {
                    MeasuredPlaybackDialog(
                        origin = null,
                        ownerKey = owner.value,
                        onDismissRequest = { completions++ },
                    ) {
                        TextButton(onClick = dismiss) { Text("Close fullscreen") }
                    }
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Close fullscreen").performClick()
        if (!animate) {
            // Commit the snapped target; there must be no timed exit to wait for.
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertEquals(1, completions) }
            return
        }
        rule.mainClock.advanceTimeBy(80)
        rule.runOnIdle {
            assertEquals(0, completions)
            if (replace) owner.value++
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertEquals(if (replace) 0 else 1, completions) }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle { assertEquals(if (replace) 0 else 1, completions) }
    }
}
