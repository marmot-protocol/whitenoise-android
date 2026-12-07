package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compact-height decisions follow the measured post-inset viewport, never the
 * orientation label, and the composer ceiling adds measured lines to a roomy
 * viewport while preserving a viable compact-height fallback.
 */
class ConversationCompactHeightTest {
    @Test
    fun portraitWithImeOpenStaysRegular() {
        // 780dp window, 24dp status bar, ~320dp IME: ~436dp remains.
        assertFalse(
            conversationUsesCompactHeight(
                containerHeightPx = 780,
                statusBarTopPx = 24,
                imeTargetBottomPx = 320,
                navigationBottomPx = 48,
                compactThresholdPx = 240f,
            ),
        )
    }

    @Test
    fun landscapeWithImeOpenIsCompact() {
        // 411dp window, ~220dp IME: ~167dp remains.
        assertTrue(
            conversationUsesCompactHeight(
                containerHeightPx = 411,
                statusBarTopPx = 24,
                imeTargetBottomPx = 220,
                navigationBottomPx = 48,
                compactThresholdPx = 240f,
            ),
        )
    }

    @Test
    fun landscapeWithoutImeStaysRegular() {
        assertFalse(
            conversationUsesCompactHeight(
                containerHeightPx = 411,
                statusBarTopPx = 24,
                imeTargetBottomPx = 0,
                navigationBottomPx = 48,
                compactThresholdPx = 240f,
            ),
        )
    }

    @Test
    fun theLargerOfImeAndNavigationInsetsDrivesTheDecision() {
        // Three-button navigation taller than a collapsed IME must not read as
        // extra viewport.
        assertTrue(
            conversationUsesCompactHeight(
                containerHeightPx = 300,
                statusBarTopPx = 24,
                imeTargetBottomPx = 0,
                navigationBottomPx = 48,
                compactThresholdPx = 240f,
            ),
        )
    }

    @Test
    fun anUnmeasuredContainerNeverReportsCompact() {
        assertFalse(
            conversationUsesCompactHeight(
                containerHeightPx = 0,
                statusBarTopPx = 0,
                imeTargetBottomPx = 0,
                navigationBottomPx = 0,
                compactThresholdPx = 240f,
            ),
        )
    }

    /** Regular remainders keep half, compact ones get the viable allowance and tiny ones keep all of it. */
    @Test
    fun defaultCeilingFollowsTheRemainder() {
        listOf(
            600.dp to 300.dp,
            292.dp to 146.dp,
            150.dp to CompactViableComposerHeight,
            90.dp to 90.dp,
            48.dp to 48.dp,
            30.dp to 30.dp,
        ).forEach { (remainder, ceiling) ->
            assertEquals("remainder $remainder", ceiling, resolveAutomaticComposerCeiling(remainder))
        }
    }

    /** Measured line spacing adds five visible lines when the viewport can spare them. */
    @Test
    fun regularViewportsGrowByFiveMeasuredLines() {
        assertEquals(420.dp, resolveAutomaticComposerCeiling(600.dp, measuredEditorLineHeight = 24.dp))
        assertEquals(470.dp, resolveAutomaticComposerCeiling(700.dp, measuredEditorLineHeight = 24.dp))
        assertEquals(560.dp, resolveAutomaticComposerCeiling(800.dp, measuredEditorLineHeight = 32.dp))
    }

    /** At the same viewport height, each extra rendered line-height dp adds five dp before the reading cap. */
    @Test
    fun largerMeasuredLineHeightAddsFiveTimesTheDifference() {
        val normal = resolveAutomaticComposerCeiling(800.dp, measuredEditorLineHeight = 20.dp)
        val scaled = resolveAutomaticComposerCeiling(800.dp, measuredEditorLineHeight = 28.dp)

        assertEquals(500.dp, normal)
        assertEquals(540.dp, scaled)
        assertEquals(40.dp, scaled - normal)
    }

    /** Small windows keep a reading area and ramp growth smoothly from compact mode. */
    @Test
    fun narrowAndImeViewportsLimitExtraLines() {
        assertEquals(132.dp, resolveAutomaticComposerCeiling(264.dp, measuredEditorLineHeight = 24.dp))
        assertEquals(135.dp, resolveAutomaticComposerCeiling(266.dp, measuredEditorLineHeight = 24.dp))
        assertEquals(174.dp, resolveAutomaticComposerCeiling(292.dp, measuredEditorLineHeight = 24.dp))
        assertEquals(280.dp, resolveAutomaticComposerCeiling(400.dp, measuredEditorLineHeight = 48.dp))
        assertEquals(90.dp, resolveAutomaticComposerCeiling(90.dp, measuredEditorLineHeight = 24.dp))
    }

    /** Suppression keys on the resolved ceiling: every remainder clamped to the viable allowance pins the controls. */
    @Test
    fun onlyAClampedCeilingSuppressesTheExpandedControlLayout() {
        val cases = listOf(112.dp to true, 252.dp to true, 264.dp to true, 266.dp to false, 600.dp to false)
        cases.forEach { (remainder, suppressed) ->
            assertEquals(
                "remainder $remainder",
                suppressed,
                composerMultilineControlsSuppressed(resolveAutomaticComposerCeiling(remainder)),
            )
        }
    }

    /**
     * The compact top bar holds one line of title text, so enlarged
     * accessibility text grows the bar (and the matching composer clearance)
     * with the scale instead of clipping the line at the 1x height.
     */
    @Test
    fun compactTopBarChromeScalesWithEnlargedFontsAndNeverShrinks() {
        assertEquals(48.dp, compactTopBarHeightFor(fontScale = 1f))
        assertEquals(60.dp, compactTopBarHeightFor(fontScale = 1.25f))
        assertEquals(48.dp, compactTopBarHeightFor(fontScale = 0.85f))
        assertEquals(60.dp, compactTopClearanceFor(fontScale = 1.25f))
        assertEquals(48.dp, compactTopClearanceFor(fontScale = 0.85f))
    }

    /**
     * The compact viewport is a fixed budget shared with the composer, so bar
     * growth is bounded: past the cap the title ellipsizes instead of the bar
     * starving the editor below one line.
     */
    @Test
    fun compactTopBarChromeGrowthIsBoundedSoTheComposerKeepsItsShare() {
        assertEquals(72.dp, compactTopBarHeightFor(fontScale = 2f))
        assertEquals(72.dp, compactTopBarHeightFor(fontScale = 3f))
        assertEquals(72.dp, compactTopClearanceFor(fontScale = 2f))
    }
}
