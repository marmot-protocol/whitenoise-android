package dev.ipf.whitenoise.android.ui.group

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** A pending prune confirmation belongs to the exact protocol timer it was raised against. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-xhdpi")
class DisappearingTimerEditorStaleConfirmTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Another admin moving an out-of-range timer to another out-of-range value drops the open warning. */
    @Test fun aChangeBetweenOutOfRangeTimersDropsThePendingWarning() {
        val beyondLong = Long.MAX_VALUE.toULong() + 1uL
        val current = mutableStateOf(beyondLong)
        var applied: Long? = null
        composeRule.setUiOtherContent {
            DisappearingTimerEditor(
                open = true,
                currentSecs = current.value,
                editable = true,
                identity = null,
                resetKeys = arrayOf(),
                onDismiss = {},
                onApply = { applied = it },
            )
        }
        composeRule.onNodeWithTag(disappearingPresetTag(300L)).performClick()
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertIsDisplayed()
        composeRule.runOnIdle { current.value = beyondLong + 1uL }
        composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertDoesNotExist()
        assertNull(applied)
    }

    @Test fun sliderValueRoundsFractionalStepsAndPresetGridTopStaysStableAcrossConfirm() {
        assertEquals(3, roundDisappearingSliderValue(2.999f, 59))
        assertEquals(1, roundDisappearingSliderValue(0.2f, 59))
        val open = mutableStateOf(true)
        var applied: Long? = null
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                DisappearingTimerEditor(
                    open = open.value,
                    currentSecs = 3600uL,
                    editable = true,
                    identity = null,
                    resetKeys = arrayOf(),
                    onDismiss = { open.value = false },
                    onApply = { applied = it },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        try {
            val initialTop = composeRule.onNodeWithTag(disappearingPresetTag(300L)).getUnclippedBoundsInRoot().top
            composeRule.onNodeWithTag(disappearingPresetTag(300L)).performClick()
            composeRule.mainClock.advanceTimeByFrame()
            val firstOpenFrameTop =
                composeRule.onNodeWithTag(disappearingPresetTag(300L)).getUnclippedBoundsInRoot().top
            val openDelta = abs((firstOpenFrameTop - initialTop).value)
            assertTrue("Opening confirm jumped preset grid on frame 1 (delta=$openDelta)", openDelta < 8f)
            composeRule.mainClock.advanceTimeBy(400)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(DISAPPEARING_CONFIRM_TAG).assertIsDisplayed()
            composeRule.onNodeWithText("Cancel").performClick()
            var previousTop = composeRule.onNodeWithTag(disappearingPresetTag(300L)).getUnclippedBoundsInRoot().top
            repeat(24) {
                composeRule.mainClock.advanceTimeByFrame()
                val nextTop = composeRule.onNodeWithTag(disappearingPresetTag(300L)).getUnclippedBoundsInRoot().top
                val closeDelta = abs((nextTop - previousTop).value)
                assertTrue("Closing confirm jumped preset grid in one frame (delta=$closeDelta)", closeDelta < 8f)
                previousTop = nextTop
            }
            composeRule.mainClock.advanceTimeBy(200)
            composeRule.waitForIdle()
            val restoredTop = composeRule.onNodeWithTag(disappearingPresetTag(300L)).getUnclippedBoundsInRoot().top
            assertEquals("Preset grid top must remain stable across confirm open/close", initialTop, restoredTop)
            assertNull(applied)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }
}
