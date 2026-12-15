package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A popup flight starts when the host can draw and Android has supplied the keyboard destination. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerEditKeyboardStartTest {
    @get:Rule val rule = createComposeRule()
    private val metrics = mutableStateOf(EditImeMetrics(0, 0, 24, null))
    private val picture = BubbleFrameHandoff()
    private var started = false

    /** Drive the two independent signals under the same test clock. */
    private fun start(coupled: Boolean = true) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) {
                picture.awaitEditStart(EditFlightImeState(coupled)) { metrics.value }
                started = true
            }
        }
        rule.mainClock.advanceTimeByFrame()
    }

    /** Do not complete a fast bubble flight ahead of a slow keyboard's first inset. */
    @Test
    fun firstPictureWaitsForTheDestinationButNotForTheRise() {
        picture.release()
        start()
        rule.mainClock.advanceTimeBy(48)
        assertFalse(started)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 248) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** A slow host submission must absorb the keyboard budget instead of adding it afterwards. */
    @Test
    fun missingKeyboardAndCommitShareOneDeadline() {
        start()
        rule.mainClock.advanceTimeBy(144)
        assertFalse(started)
        picture.release()
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** A visible floating keyboard has no docked target. */
    @Test
    fun floatingKeyboardReleasesWithThePicture() {
        metrics.value = metrics.value.copy(imeVisible = true)
        picture.release()
        start()
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** No soft keyboard request is expected from hardware input. */
    @Test
    fun physicalKeyboardUsesOnlyTheFrameCommit() {
        picture.release()
        start(coupled = false)
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }
}
