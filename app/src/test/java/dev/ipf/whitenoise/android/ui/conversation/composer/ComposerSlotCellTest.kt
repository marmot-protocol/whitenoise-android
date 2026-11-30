package dev.ipf.whitenoise.android.ui.conversation.composer

import org.junit.Assert.assertEquals
import org.junit.Test

/** Packed toolbar slots fill rows in order and leave spare columns only at the group's open edge. */
class ComposerSlotCellTest {
    /** Start groups fill from the first column, wrapping to the next row. */
    @Test
    fun startGroupFillsFromItsStart() {
        assertEquals(listOf(0 to 0, 0 to 1, 0 to 2, 1 to 0), (0 until 4).map { composerSlotCell(it, 4, 3, false) })
    }

    /** End groups keep every row, including a partial last row, against their end. */
    @Test
    fun endGroupRowsEndAtTheGroupEnd() {
        assertEquals(listOf(0 to 1, 0 to 2), (0 until 2).map { composerSlotCell(it, 2, 3, true) })
        assertEquals(listOf(0 to 0, 0 to 1, 0 to 2, 1 to 2), (0 until 4).map { composerSlotCell(it, 4, 3, true) })
    }

    /** A degenerate column count still yields one slot per row rather than dividing by zero. */
    @Test
    fun zeroColumnsStacksSlots() {
        assertEquals(listOf(0 to 0, 1 to 0), (0 until 2).map { composerSlotCell(it, 2, 0, false) })
    }
}
