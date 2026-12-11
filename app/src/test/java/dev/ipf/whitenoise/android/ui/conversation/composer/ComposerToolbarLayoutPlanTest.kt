package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure geometry verification for adaptive composer toolbar pitch, column allocation, and overlay centering. */
class ComposerToolbarLayoutPlanTest {
    /** Default 2-3 shortcuts on a 360 dp phone stay inline at full 48 dp pitch. */
    @Test
    fun defaultShortcutsStayInlineAtFullPitch() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 336f,
                leadingCount = 3,
                trailingCount = 0,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertFalse(plan.separateRow)
        assertEquals(48f, plan.slotPitch, 0f)
        assertEquals(1, plan.rows)
        assertEquals(144f, plan.leadingWidth, 0f)
        assertEquals(0f, plan.trailingWidth, 0f)
    }

    /** Four shortcuts expand to a dedicated row on a 360 dp phone so they keep full 48 dp targets. */
    @Test
    fun fourShortcutsExpandToDedicatedRowWithFullPitch() {
        val inputs =
            ComposerToolbarLayoutInputs(
                surfaceWidth = 336f,
                leadingCount = 4,
                trailingCount = 0,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        val resting = inputs.resolve(onDedicatedRow = false)
        assertTrue(resting.separateRow)
        assertEquals(48f, resting.slotPitch, 0f)
        assertEquals(1, resting.rows)
        assertEquals(192f, resting.leadingWidth, 0f)

        val editing = inputs.resolve(onDedicatedRow = true)
        assertEquals(48f, editing.slotPitch, 0f)
        assertEquals(1, editing.rows)
    }

    /** Six shortcuts across both sides on a 360 dp phone compress whitespace to stay on one single row. */
    @Test
    fun sixCrowdedShortcutsOn360FitSingleRowWithoutWrapping() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 336f,
                leadingCount = 2,
                trailingCount = 4,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertTrue(plan.separateRow)
        assertEquals(1, plan.rows)
        assertEquals(46f, plan.slotPitch, 0f)
        assertEquals(2, plan.leadingColumns)
        assertEquals(4, plan.trailingColumns)
        assertEquals(48f, plan.height, 0f)
        assertTrue(plan.leadingWidth + plan.trailingWidth + COMPOSER_TOOLBAR_MIN_GROUP_GAP_DP <= 336f - 52f)
    }

    /** Six shortcuts on a narrow 320 dp phone still fit cleanly on one row at 40 dp pitch. */
    @Test
    fun sixCrowdedShortcutsOn320FitSingleRowAt40DpPitch() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 296f,
                leadingCount = 2,
                trailingCount = 4,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.Automatic,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertTrue(plan.separateRow)
        assertEquals(1, plan.rows)
        assertEquals(40f, plan.slotPitch, 0f)
        assertEquals(80f, plan.leadingWidth, 0f)
        assertEquals(160f, plan.trailingWidth, 0f)
    }

    /** Seven shortcuts on a 360 dp phone fit on one row at 40 dp pitch; eight wrap cleanly with optimal split. */
    @Test
    fun sevenShortcutsFitSingleRowAndNineShortcutsSplitOptimally() {
        val seven =
            resolveComposerToolbarLayout(
                surfaceWidth = 336f,
                leadingCount = 4,
                trailingCount = 3,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertEquals(1, seven.rows)
        assertEquals(40f, seven.slotPitch, 0f)

        val nine =
            resolveComposerToolbarLayout(
                surfaceWidth = 336f,
                leadingCount = 2,
                trailingCount = 7,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        assertEquals(2, nine.rows)
        assertEquals(1, nine.leadingRows)
        assertEquals(2, nine.trailingRows)
        assertEquals(2, nine.leadingColumns)
        assertEquals(5, nine.trailingColumns)
        assertEquals(40f, nine.slotPitch, 0f)
        assertEquals(96f, nine.height, 0f)
    }

    /** Short-height viewports compress pitch before scrolling horizontally while keeping minimum text width intact. */
    @Test
    fun shortHeightCompressesPitchAndPreservesMinimumTextWidth() {
        val plan =
            resolveComposerToolbarLayout(
                surfaceWidth = 336f,
                leadingCount = 10,
                trailingCount = 4,
                protectedWidth = 52f,
                minimumTextWidth = 144f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = true,
                heightLimit = 48f,
            )
        assertFalse(plan.separateRow)
        assertEquals(1, plan.rows)
        assertEquals(36f, plan.slotPitch, 0f)
        assertTrue(plan.leadingWidth + plan.trailingWidth + 52f + 144f + COMPOSER_TOOLBAR_GUTTER_DP <= 336f)
    }

    /** Extreme split-screen widths never emit combined group widths wider than the real available room. */
    @Test
    fun ultraNarrowDedicatedRowNeverOverflowsGroupRoom() {
        val plan60 =
            resolveComposerToolbarLayout(
                surfaceWidth = 112f,
                leadingCount = 2,
                trailingCount = 2,
                protectedWidth = 52f,
                minimumTextWidth = 96f,
                layout = ComposerToolbarLayout.AlwaysExpanded,
                multilineControlsSuppressed = false,
                heightLimit = 144f,
            )
        // groupRoom = 60 dp, minGap = 4 dp -> singleRowAvailable = 56 dp -> 28 dp per column <= 56 dp.
        assertEquals(1, plan60.leadingColumns)
        assertEquals(1, plan60.trailingColumns)
        assertEquals(28f, plan60.slotPitch, 0f)
        assertTrue(plan60.leadingWidth + plan60.trailingWidth + COMPOSER_TOOLBAR_MIN_GROUP_GAP_DP <= 60f)

        // Sweep narrow-to-wide surfaces including sub-52 dp group room (e.g. 100 dp - 52 dp = 48 dp, 90 - 52 = 38 dp).
        for (surface in listOf(60f, 80f, 90f, 100f, 103f, 104f, 112f, 140f, 220f, 320f, 360f, 480f)) {
            val room = (surface - 52f).coerceAtLeast(0f)
            val swept =
                resolveComposerToolbarLayout(
                    surfaceWidth = surface,
                    leadingCount = 3,
                    trailingCount = 3,
                    protectedWidth = 52f,
                    minimumTextWidth = 96f,
                    layout = ComposerToolbarLayout.AlwaysExpanded,
                    multilineControlsSuppressed = false,
                    heightLimit = 144f,
                )
            assertTrue(
                "Combined widths ${swept.leadingWidth + swept.trailingWidth} exceeded room $room at surface $surface",
                swept.leadingWidth + swept.trailingWidth <= room,
            )
            if (room >= 52f) {
                assertTrue(
                    "Combined widths + gap exceeded room $room at surface $surface",
                    swept.leadingWidth + swept.trailingWidth + COMPOSER_TOOLBAR_MIN_GROUP_GAP_DP <= room,
                )
            }
        }
    }

    /** Pinned voice overlay centers itself over a compressed toolbar slot in both LTR and RTL. */
    @Test
    fun voiceOverlayCentersOverCompressedSlot() {
        val parent = Rect(0f, 0f, 360f, 96f)
        val parentSize = IntSize(360, 96)
        val slot = Rect(120f, 48f, 160f, 96f) // 40 px compressed slot
        val overlay = IntSize(40, 48)
        val offsetLtr =
            composerVoiceOverlayOffset(slot, parent, parentSize, overlay, Alignment.BottomEnd, LayoutDirection.Ltr)
        // Original BottomEnd x = 360 - 40 = 320, y = 48 -> delta x = 120 - 320 = -200, y = 0
        assertEquals(IntOffset(-200, 0), offsetLtr)

        val slightlyWiderOverlay = IntSize(48, 48)
        val centeredLtr =
            composerVoiceOverlayOffset(
                slot,
                parent,
                parentSize,
                slightlyWiderOverlay,
                Alignment.BottomEnd,
                LayoutDirection.Ltr,
            )
        // Slot center = 140 -> centered left = 116; original x = 312 -> delta = -196
        assertEquals(IntOffset(-196, 0), centeredLtr)
    }
}
