package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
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

/** Closing search arms immediately without a blank frame, and reopening mid-collapse preserves width. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h200dp-mdpi")
class SearchExpandRevealBehaviorTest {
    @get:Rule val rule = createComposeRule()

    @Test fun closingSearchArmsCollapseSynchronouslyAndReopenResumesWidth() {
        val open = mutableStateOf(true)
        lateinit var collapse: SearchCollapse
        var closingOnFirstClosedComposition: Boolean? = null
        rule.setContent {
            WhiteNoiseTheme {
                collapse = rememberSearchCollapse(open.value, animationsEnabled = true)
                SideEffect {
                    if (!open.value && closingOnFirstClosedComposition == null) {
                        closingOnFirstClosedComposition = collapse.closing
                    }
                }
                Surface(Modifier.fillMaxWidth().searchCollapseHost(collapse)) {
                    CompositionLocalProvider(LocalSearchCollapse provides collapse) {
                        Box(Modifier.padding(16.dp)) {
                            if (open.value) {
                                OutlinedTextField(
                                    value = "",
                                    onValueChange = {},
                                    modifier = Modifier.fillMaxWidth().searchExpandReveal(animationsEnabled = true),
                                )
                            } else {
                                Spacer(Modifier.fillMaxWidth().height(56.dp))
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        // Draw once so the open field records its picture for the close.
        rule.onRoot().captureToImage()
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            open.value = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        // Before the close LaunchedEffect runs, pendingClose already armed closing during composition.
        assertEquals("collapse must be armed on the first closed composition", true, closingOnFirstClosedComposition)
        rule.onRoot().captureToImage()
        assertTrue("collapse stays armed on the first post-close frame", collapse.closing)
        rule.mainClock.advanceTimeBy(SEARCH_COLLAPSE_MILLIS / 2L)
        val midCollapse = collapse.currentCloseProgress()
        assertTrue("mid-collapse progress should be partial: $midCollapse", midCollapse in 0.05f..0.95f)
        rule.runOnUiThread {
            open.value = true
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onRoot().captureToImage()
        assertTrue(
            "reopening mid-collapse should preserve width instead of snapping to 0%: ${collapse.revealProgress}",
            collapse.revealProgress >= midCollapse * 0.5f,
        )
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertFalse("collapse clears once reopened and settled", collapse.closing)
    }

    /** Interrupting an early search reveal with Back carries full rendered opacity instead of dropping sharply. */
    @Test fun earlyBackDuringExpandPreservesLiveAlphaWithoutDroppingToProgressAlpha() {
        assertEquals(1f, searchCollapseAlpha(0.12f, startProgress = 0.12f, startAlpha = 1f), 0.001f)
        assertEquals(0.5f, searchCollapseAlpha(0.06f, startProgress = 0.12f, startAlpha = 1f), 0.001f)
        assertEquals(0f, searchCollapseAlpha(0f, startProgress = 0.12f, startAlpha = 1f), 0.001f)
        assertEquals(0.5f, searchCollapseAlpha(0.15f, startProgress = 1f, startAlpha = 1f), 0.001f)
        assertEquals(0.5f, searchRevealAlpha(0.06f, resumedFrom = 0.06f, resumedFromAlpha = 0.5f), 0.001f)
        assertEquals(1f, searchRevealAlpha(0.3f, resumedFrom = 0.06f, resumedFromAlpha = 0.5f), 0.001f)

        val open = mutableStateOf(true)
        lateinit var collapse: SearchCollapse
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme {
                collapse = rememberSearchCollapse(open.value, animationsEnabled = true)
                Surface(Modifier.fillMaxWidth().searchCollapseHost(collapse)) {
                    CompositionLocalProvider(LocalSearchCollapse provides collapse) {
                        Box(Modifier.padding(16.dp)) {
                            if (open.value) {
                                OutlinedTextField(
                                    value = "",
                                    onValueChange = {},
                                    modifier = Modifier.fillMaxWidth().searchExpandReveal(animationsEnabled = true),
                                )
                            } else {
                                Spacer(Modifier.fillMaxWidth().height(56.dp))
                            }
                        }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(24)
        rule.onRoot().captureToImage()
        val earlyProgress = collapse.revealProgress
        assertTrue("reveal should still be early (< 0.3): $earlyProgress", earlyProgress in 0.02f..0.29f)
        assertEquals("open reveal renders at full opacity", 1f, collapse.revealAlpha, 0.001f)

        rule.runOnUiThread {
            open.value = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        assertTrue("collapse is armed on early Back", collapse.closing)
        assertEquals(
            "early Back must carry the live full opacity instead of jumping to progress / fade",
            1f,
            collapse.currentCloseAlpha(),
            0.05f,
        )
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertFalse(collapse.closing)
    }
}
