package dev.ipf.whitenoise.android.ui

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.settings.StorageUsagePanel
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

/** Running animations are read while drawing, so their frames never recompose the composable that owns them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DrawPhaseAnimationRecompositionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun storagePlaceholderPulseDoesNotRecomposeTheTrack() {
        rule.mainClock.autoAdvance = false
        rule.setContent { WhiteNoiseTheme { StorageUsagePanel(usage = null) } }
        rule.mainClock.advanceTimeByFrame()
        val before = frame()

        val runs = countComposableRuns("StorageUsagePlaceholderBar") { advanceFrames(FRAMES) }

        assertFalse("the calculating pulse must keep moving", before.sameAs(frame()))
        assertEquals("the calculating pulse must not recompose the placeholder track", 0, runs)
    }

    @Test fun storagePlaceholderHoldsStillWithSystemAnimationsOff() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            // The theme supplies the system setting, so the override has to sit inside it.
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                    StorageUsagePanel(usage = null)
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        val before = frame()

        advanceFrames(FRAMES)

        assertTrue("the placeholder track must not pulse with system animations off", before.sameAs(frame()))
    }

    @Test fun disclosureChevronTurnRecomposesOnlyForTheToggle() {
        val expanded = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent { WhiteNoiseTheme { DisclosureChevron(expanded.value) } }
        rule.mainClock.advanceTimeByFrame()
        val collapsed = frame()

        var turning: Bitmap? = null
        var settled: Bitmap? = null
        val runs =
            countComposableRuns("DisclosureChevron") {
                rule.runOnUiThread {
                    expanded.value = true
                    Snapshot.sendApplyNotifications()
                }
                advanceFrames(TURN_FRAMES)
                turning = frame()
                advanceFrames(FRAMES * 2)
                settled = frame()
            }

        assertFalse("the chevron must have started turning", collapsed.sameAs(turning))
        assertFalse("the chevron must finish its turn", checkNotNull(turning).sameAs(settled))
        assertEquals("only the toggle itself may recompose the chevron", 1, runs)
    }

    private fun advanceFrames(count: Int) = repeat(count) { rule.mainClock.advanceTimeByFrame() }

    private fun frame(): Bitmap = rule.onRoot().captureToImage().asAndroidBitmap()

    private companion object {
        /** Ten 16 ms frames stay inside one leg of the pulse. */
        const val FRAMES = 10

        /** Five frames land mid-turn on the chevron's motion clock. */
        const val TURN_FRAMES = 5
    }
}
