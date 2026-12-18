package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The group sheet and the default Settings timer use the same custom controls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DisappearingCustomReadoutTest {
    @get:Rule
    val rule = createComposeRule()
    private val state = DisappearingCustomState(300L)

    /** Read the first frame of each change while the pointer is still down, including a reversal. */
    @Test fun sliderDrawsOneDurationPerFrameAndResumesFromTheReleaseValue() {
        render(motion = true)
        val slider = rule.onNodeWithTag(DISAPPEARING_CUSTOM_SLIDER_TAG)
        rule.mainClock.autoAdvance = false
        slider.performTouchInput {
            down(Offset(width * 0.1f, center.y))
            moveTo(Offset(width * 0.35f, center.y))
        }
        val first = checkNextFrame()
        assertTrue(first > 5)
        slider.performTouchInput { moveTo(Offset(width * 0.75f, center.y)) }
        val second = checkNextFrame()
        assertTrue(second > first)
        slider.performTouchInput { moveTo(Offset(width * 0.5f, center.y)) }
        val last = checkNextFrame()
        assertTrue(last < second)
        slider.performTouchInput { up() }
        checkNextFrame()
        rule.mainClock.autoAdvance = true
        rule.onNodeWithTag(DISAPPEARING_CUSTOM_INCREASE_TAG).performClick()
        rule.onNodeWithText("${last + 1} minutes").assertIsDisplayed()
    }

    /** Reduced motion replaces the label even on the first frame of an ordinary change. */
    @Test fun reducedMotionDoesNotKeepTheOldDuration() {
        render(motion = false)
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { state.value = 13 }
        checkNextFrame()
        rule.onNodeWithText("13 minutes").assertIsDisplayed()
    }

    /** Query the full tree so an old label that still paints cannot hide behind merged semantics. */
    private fun checkNextFrame(): Int {
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        val value = rule.runOnIdle { state.value }
        rule.onAllNodesWithText(" minutes", substring = true, useUnmergedTree = true).assertCountEquals(1)
        rule.onNodeWithText("$value minutes").assertIsDisplayed()
        return value
    }

    /** Seed the shared control at the same five-minute preset as the device recording. */
    private fun render(motion: Boolean) {
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                    DisappearingCustomControls(state)
                }
            }
        }
        rule.onNodeWithText("5 minutes").assertIsDisplayed()
    }
}
