package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.composer.composerBottomInset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Compact height follows the measured post-inset viewport, not orientation; the composer keeps a viable fallback. */
class ConversationCompactHeightTest {
    /** A returning keyboard cannot force compact controls by charging the same inset twice. */
    @Test
    fun returningKeyboardUsesOnlyTheInsetStillOutsideTheScaffoldHold() {
        val held = 300.dp
        val available = 780.dp - held
        val topClearance = 76.dp
        listOf(280.dp to 0.dp, 300.dp to 0.dp, 340.dp to 40.dp).forEach { (target, expectedInset) ->
            val inset =
                composerBottomInset(
                    imeTargetBottom = target,
                    navigationBottom = 24.dp,
                    heldImeBottom = held,
                )
            assertEquals(expectedInset, inset)
            val ceiling = resolveAutomaticComposerCeiling(available - topClearance - inset)
            assertFalse(composerMultilineControlsSuppressed(ceiling))
        }
    }

    /** A held keyboard reserves the bottom navigation bar even between keyboard windows. */
    @Test
    fun heldKeyboardBudgetReservesNavigationOnce() {
        assertEquals(0.dp, composerBottomInset(300.dp, 48.dp, heldImeBottom = 300.dp))
        assertEquals(0.dp, composerBottomInset(0.dp, 48.dp, heldImeBottom = 300.dp))
        assertEquals(40.dp, composerBottomInset(340.dp, 48.dp, heldImeBottom = 300.dp))
        assertEquals(252.dp, composerBottomInset(300.dp, 48.dp, heldImeBottom = 16.dp))
        assertEquals(300.dp, composerBottomInset(300.dp, 48.dp, heldImeBottom = null))
        assertEquals(48.dp, composerBottomInset(0.dp, 48.dp, heldImeBottom = null))
    }

    /** Compact height is decided from the viewport left after the status bar, IME and navigation insets. */
    @Test
    fun compactHeightFollowsTheMeasuredPostInsetViewport() {
        // Rows: container, status bar, IME, navigation inset, expected compact.
        listOf(
            // 780dp window, 24dp status bar, ~320dp IME: ~436dp remains.
            listOf(780, 24, 320, 48) to false,
            // 411dp landscape window, ~220dp IME: ~167dp remains.
            listOf(411, 24, 220, 48) to true,
            listOf(411, 24, 0, 48) to false,
            // A navigation inset taller than a collapsed IME must not read as extra viewport.
            listOf(300, 24, 0, 48) to true,
            // An unmeasured container never reports compact.
            listOf(0, 0, 0, 0) to false,
        ).forEach { (px, compact) ->
            assertEquals(
                "insets $px",
                compact,
                conversationUsesCompactHeight(
                    containerHeightPx = px[0],
                    statusBarTopPx = px[1],
                    imeTargetBottomPx = px[2],
                    navigationBottomPx = px[3],
                    compactThresholdPx = 240f,
                ),
            )
        }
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

    /** Large accessibility text grows the compact bar and its composer clearance instead of clipping the title. */
    @Test
    fun compactTopBarChromeScalesWithEnlargedFontsAndNeverShrinks() {
        assertEquals(48.dp, compactTopBarHeightFor(fontScale = 1f))
        assertEquals(60.dp, compactTopBarHeightFor(fontScale = 1.25f))
        assertEquals(48.dp, compactTopBarHeightFor(fontScale = 0.85f))
        assertEquals(60.dp, compactTopClearanceFor(fontScale = 1.25f))
        assertEquals(48.dp, compactTopClearanceFor(fontScale = 0.85f))
    }

    /** Bar growth is capped: past the cap the title ellipsizes so the editor keeps at least one line. */
    @Test
    fun compactTopBarChromeGrowthIsBoundedSoTheComposerKeepsItsShare() {
        assertEquals(72.dp, compactTopBarHeightFor(fontScale = 2f))
        assertEquals(72.dp, compactTopBarHeightFor(fontScale = 3f))
        assertEquals(72.dp, compactTopClearanceFor(fontScale = 2f))
    }
}
