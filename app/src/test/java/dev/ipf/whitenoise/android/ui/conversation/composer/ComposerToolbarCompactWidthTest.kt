package dev.ipf.whitenoise.android.ui.conversation.composer

import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerToolbarCompactWidthTest {
    /** Keeps every configured target when the short-height viewport has enough spare width. */
    @Test
    fun wideCompressedViewportsKeepAllDefaultActionsReachable() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 780f,
                leadingCount = 3,
                trailingCount = 0,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = true,
                heightLimit = 48f,
            )
        assertEquals(144f, plan.leadingWidth, 0f)
        assertTrue(plan.leadingWidth + 52f + 96f + COMPOSER_TOOLBAR_GUTTER_DP <= 780f)
    }

    /** Reserves readable large text before assigning compact targets to horizontal overflow. */
    @Test
    fun narrowCompressedViewportsUseSpareWidthAndRetainTheLargeTextMinimum() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 360f,
                leadingCount = 13,
                trailingCount = 0,
                protectedWidth = 52f,
                minimumTextWidth = 144f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = true,
                heightLimit = 48f,
            )
        assertEquals(144f, plan.leadingWidth, 0f)
        assertEquals(36f, plan.slotPitch, 0f)
        assertTrue(plan.leadingWidth + 52f + 144f + COMPOSER_TOOLBAR_GUTTER_DP <= 360f)
    }

    /** Avoids losing actions during the initial unconstrained measurement. */
    @Test
    fun unboundedInitialMeasurementRetainsEveryConfiguredTarget() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = Float.POSITIVE_INFINITY,
                leadingCount = 13,
                trailingCount = 0,
                protectedWidth = 48f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = true,
                heightLimit = 48f,
            )
        assertEquals(624f, plan.leadingWidth, 0f)
    }

    /** The end group beside Send is sized to its exact columns, leaving no gap before Send. */
    @Test
    fun expandedEndGroupHugsSendWithOnlyItsOwnColumns() {
        val twoEach =
            resolveComposerToolbarLayout(
                surfaceWidth = 352f,
                leadingCount = 2,
                trailingCount = 2,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertEquals(96f, twoEach.trailingWidth, 0f)
        val trailingOnly =
            resolveComposerToolbarLayout(
                surfaceWidth = 352f,
                leadingCount = 0,
                trailingCount = 1,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertEquals(48f, trailingOnly.trailingWidth, 0f)
        val leadingOnly =
            resolveComposerToolbarLayout(
                surfaceWidth = 352f,
                leadingCount = 3,
                trailingCount = 0,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertEquals(0f, leadingOnly.trailingWidth, 0f)
    }

    /** Draft jumps join a compact row only when every configured action keeps a full-pitch target. */
    @Test
    fun compactRowAdmitsActionsOnlyAtFullPitch() {
        assertTrue(composerCompactRowFits(4 * 48f + 8f, 4))
        assertFalse(composerCompactRowFits(4 * 48f + 7f, 4))
        assertTrue(composerCompactRowFits(8f, 0))
        assertFalse(composerCompactRowFits(-1f, 0))
    }
}
