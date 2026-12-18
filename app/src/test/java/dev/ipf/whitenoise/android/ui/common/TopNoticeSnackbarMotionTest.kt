package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A swipe must finish before the Settings bar releases its snackbar and the first row slides back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TopNoticeSnackbarMotionTest {
    @get:Rule
    val rule = createComposeRule()
    private val snackbars = SnackbarHostState()
    private lateinit var scope: CoroutineScope
    private var result: SnackbarResult? = null

    /** Leave the dragged surface partly on screen at release so a premature dismissal is observable. */
    @Test fun swipeKeepsTheSnackbarUntilItSettlesWithoutRunningTheAction() {
        render()
        val original = rowTop()
        show()
        val open = rowTop()
        assertTrue(open > original)
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(TOP_NOTICE_REGION_TAG).performTouchInput {
            swipe(Offset(width * 0.2f, center.y), Offset(width * 0.8f, center.y), durationMillis = 400L)
        }
        rule.mainClock.advanceTimeBy(32L)
        rule.waitForIdle()
        assertNotNull(snackbars.currentSnackbarData)
        assertNull(result)
        assertEquals(open, rowTop(), 1f)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(SnackbarResult.Dismissed, result)
        rule.onNodeWithTag(TOP_NOTICE_REGION_TAG).assertDoesNotExist()
        assertEquals(original, rowTop(), 1f)
    }

    /** Measure actual content below the bar on both sides of a tap on Undo. */
    @Test fun firstRowTravelsThroughIntermediatePositionsOnShowAndAction() {
        render()
        val original = rowTop()
        rule.mainClock.autoAdvance = false
        show()
        val entering = sampleDuringResize()
        rule.mainClock.advanceTimeBy(500L)
        val open = rowTop()
        assertTrue(entering > original && entering < open)
        rule.onNodeWithText("Undo").performClick()
        val leaving = sampleDuringResize()
        assertEquals(SnackbarResult.ActionPerformed, result)
        rule.onNodeWithTag(TOP_NOTICE_REGION_TAG).assertDoesNotExist()
        assertTrue(leaving > original && leaving < open)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(original, rowTop(), 1f)
    }

    /** With motion disabled the content returns as soon as the snackbar is dismissed. */
    @Test fun reducedMotionImmediatelyRestoresTheFirstRow() {
        render(motion = false)
        val original = rowTop()
        show()
        assertTrue(rowTop() > original)
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { checkNotNull(snackbars.currentSnackbarData).dismiss() }
        assertEquals(original, sampleDuringResize(), 1f)
        assertEquals(SnackbarResult.Dismissed, result)
    }

    /** Let the new content measure before advancing its resize animation. */
    private fun sampleDuringResize(): Float {
        repeat(2) {
            rule.waitForIdle()
            rule.mainClock.advanceTimeByFrame()
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(64L)
        return rowTop()
    }

    /** Read the same row under the native scaffold's top padding throughout each transition. */
    private fun rowTop(): Float =
        rule
            .onNodeWithText("Readability preview")
            .fetchSemanticsNode()
            .boundsInRoot.top

    /** Use an actionable snackbar to distinguish a swipe from an explicit tap. */
    private fun show() {
        rule.runOnIdle {
            scope.launch {
                result = snackbars.showSnackbar("Preview unavailable", "Undo", duration = SnackbarDuration.Indefinite)
            }
        }
        rule.waitForIdle()
    }

    /** Exercise the real owning slot below the Appearance toolbar. */
    private fun render(motion: Boolean = true) {
        val host = TopNoticeHost(snackbars, notice = { null })
        rule.setContent {
            WhiteNoiseTheme {
                scope = rememberCoroutineScope()
                CompositionLocalProvider(
                    LocalTopNoticeHost provides host,
                    LocalSystemAnimationsEnabled provides motion,
                ) {
                    SettingsScaffold(title = "Appearance", onBack = {}) { Text("Readability preview") }
                }
            }
        }
    }
}
