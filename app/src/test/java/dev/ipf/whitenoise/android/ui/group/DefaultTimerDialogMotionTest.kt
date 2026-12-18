package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The default timer stays in one native dialog when its content changes height. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w412dp-h920dp-mdpi")
class DefaultTimerDialogMotionTest {
    @get:Rule
    val rule = createComposeRule()

    /** The outer window must follow the measured body without playing a second movement. */
    @Test fun customAndBackResizeTheSameDialogThroughIntermediateHeights() {
        render(motion = true)
        val root = dialog().fetchSemanticsNode().root as ViewRootForTest
        val window = rule.runOnIdle { (root.view.parent as DialogWindowProvider).window }
        rule.runOnIdle { assertFalse(window.attributes.canPlayMoveAnimation()) }
        val tall = height()
        val width = dialog().fetchSemanticsNode().boundsInRoot.width
        rule.mainClock.autoAdvance = false
        openCustom()
        val entering = intermediateHeight()
        assertEquals(width, dialog().fetchSemanticsNode().boundsInRoot.width, 1f)
        rule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).assertIsDisplayed()
        rule.mainClock.advanceTimeBy(400L)
        val short = height()
        assertTrue("expected $short < $entering < $tall", entering > short && entering < tall)
        rule.onNodeWithText("Back").performSemanticsAction(SemanticsActions.OnClick)
        val leaving = intermediateHeight()
        assertEquals(width, dialog().fetchSemanticsNode().boundsInRoot.width, 1f)
        rule.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue("expected $short < $leaving < $tall", leaving > short && leaving < tall)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(tall, height(), 1f)
        assertTrue(root === dialog().fetchSemanticsNode().root)
    }

    /** Back during a shrink must reverse from the current height with only the preset controls mounted. */
    @Test fun backDuringResizeKeepsTheIntermediateViewport() {
        render(motion = true)
        val tall = height()
        rule.mainClock.autoAdvance = false
        openCustom()
        val shrinking = intermediateHeight()
        assertTrue(shrinking < tall)
        rule.onNodeWithText("Back").performSemanticsAction(SemanticsActions.OnClick)
        val growing = intermediateHeight()
        rule.onNodeWithTag(DISAPPEARING_CUSTOM_SET_TAG).assertDoesNotExist()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue("expected $shrinking < $growing < $tall", growing > shrinking && growing < tall)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(tall, height(), 1f)
    }

    /** Android 13 lacks the window flag. Reduced motion should still measure the new content directly. */
    @Test
    @Config(sdk = [33])
    fun reducedMotionDoesNotDelayTheNewHeight() {
        render(motion = false)
        val tall = height()
        rule.mainClock.autoAdvance = false
        openCustom()
        val short = intermediateHeight()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertTrue(short < tall)
        assertEquals(short, height(), 1f)
    }

    /** Trigger the page change without letting touch injection advance the clock. */
    private fun openCustom() {
        rule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performSemanticsAction(SemanticsActions.OnClick)
    }

    /** Flush layout after each frame so the native dialog receives the intermediate measurements. */
    private fun intermediateHeight(): Float {
        repeat(5) {
            rule.waitForIdle()
            rule.mainClock.advanceTimeByFrame()
        }
        return height()
    }

    /** The tagged surface includes the title, viewport and action row. */
    private fun dialog() = rule.onNodeWithTag(DEFAULT_DISAPPEARING_DIALOG_TAG)

    /** Measure the dialog in its own root because Robolectric does not run the system window animation. */
    private fun height(): Float = dialog().fetchSemanticsNode().boundsInRoot.height

    /** Mount the actual picker, keeping actions that would exit the dialog observable. */
    private fun render(motion: Boolean) {
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                    DefaultDisappearingTimerDialog(
                        currentSecs = 300L,
                        explainer = "New chats start with this timer.",
                        onDismiss = { error("Left the timer") },
                        onPick = { error("Applied a draft") },
                    )
                }
            }
        }
        rule.onNodeWithTag(DISAPPEARING_CUSTOM_ACTION_TAG).performScrollTo().assertIsDisplayed()
        rule.waitForIdle()
    }
}
