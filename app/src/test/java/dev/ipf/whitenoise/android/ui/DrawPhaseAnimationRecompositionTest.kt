package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.settings.StorageUsagePanel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Running animations are read while drawing, so their frames never recompose the composable that owns them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DrawPhaseAnimationRecompositionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun storagePlaceholderPulseDoesNotRecomposeTheTrack() {
        rule.mainClock.autoAdvance = false
        rule.setContent { WhiteNoiseTheme { StorageUsagePanel(usage = null) } }
        rule.mainClock.advanceTimeByFrame()

        val runs = countComposableRuns("StorageUsagePlaceholderBar") { advanceFrames() }

        assertEquals("the calculating pulse must not recompose the placeholder track", 0, runs)
    }

    @Test fun disclosureChevronTurnRecomposesOnlyForTheToggle() {
        val expanded = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent { WhiteNoiseTheme { DisclosureChevron(expanded.value) } }
        rule.mainClock.advanceTimeByFrame()

        val runs =
            countComposableRuns("DisclosureChevron") {
                rule.runOnUiThread { expanded.value = true }
                advanceFrames()
            }

        assertEquals("only the toggle itself may recompose the chevron", 1, runs)
    }

    private fun advanceFrames() = repeat(FRAMES) { rule.mainClock.advanceTimeByFrame() }

    private companion object {
        /** Ten 16 ms frames stay inside both the chevron turn and one leg of the pulse. */
        const val FRAMES = 10
    }
}
