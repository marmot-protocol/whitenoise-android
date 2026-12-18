package dev.ipf.whitenoise.android.ui.conversation.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The button and the visible portion of each secondary cell share one measured edge. */
class FocusedActionRowsTest {
    @Test
    fun contractionRetainsVisibleRowsUntilTheButtonReachesThem() {
        val rows = FocusedActionRows(listOf(360, 452), List(12) { 126 }, 5, firstLevelCount = 3, disclosurePairs = true)
        val compact = rows.disclosure(0f, 388)
        val full = rows.disclosure(1f, 388)
        assertEquals(655, full.top - compact.top)
        // The panel used to have no secondary labels with 398 px left, just after crossing Report.
        val partial = rows.disclosure(398f / 655, 388)
        assertEquals(compact.top + 398, partial.top)
        for (index in 3..7) assertEquals(1f, rows.revealed(index, partial))
        for (index in 8..11) assertEquals(0f, rows.revealed(index, partial))
    }

    @Test
    fun sharedAndStandaloneSlotsStayClearInBothDirections() {
        for (first in 2..3) {
            for (extra in 2..9) {
                for (pair in listOf(true, false)) {
                    checkSlots(first, first + extra, pair)
                }
            }
        }
    }

    private fun checkSlots(
        first: Int,
        count: Int,
        pair: Boolean,
    ) {
        val rows = FocusedActionRows(listOf(110, 150), List(count) { 48 }, 2, first, pair)
        for (step in (0..100).toList() + (99 downTo 0)) {
            val edge = rows.disclosure(step / 100f, 140)
            assertTrue(edge.left + edge.width <= rows.width)
            for (index in 0 until count) {
                val slot = rows.position(index)
                val scale = rows.revealed(index, edge)
                if (index < first || step == 100) assertEquals(1f, scale)
                if (index >= first && step == 0) assertEquals(0f, scale)
                if (scale == 0f) continue
                val right = slot.x + (if (index % 2 == 0) 110 else 150) * scale
                assertTrue(slot.y + 48 * scale <= edge.top || right <= edge.left)
            }
        }
    }

    @Test
    fun tallerSecondaryActionAboveStandaloneDisclosureReachesFullSize() {
        val rows = FocusedActionRows(listOf(110, 150), listOf(48, 72, 48), 2, 1, disclosurePairs = false)
        val slot = rows.position(1)
        for (step in 0..100) {
            val edge = rows.disclosure(step / 100f, 170)
            val fraction = rows.revealed(1, edge)
            assertTrue(slot.y + 72 * fraction <= edge.top)
            if (step == 0) assertEquals(0f, fraction)
            if (step == 100) assertEquals(1f, fraction)
        }
    }

    @Test
    fun wrappedLabelsUseTheirMeasuredHeight() {
        val rows =
            FocusedActionRows(listOf(180), listOf(68, 96, 72, 120), 2, 1, disclosurePairs = false)
        val edge = rows.disclosure(0.5f, 250)
        assertEquals(FocusedDisclosureFrame(0, 217, 180), edge)
        assertEquals(1f, rows.revealed(1, edge))
        assertEquals(47f / 72, rows.revealed(2, edge))
        assertEquals(0f, rows.revealed(3, edge))
    }
}
