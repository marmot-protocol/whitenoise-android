package dev.ipf.whitenoise.android.ui.conversation.composer

import org.junit.Assert.assertEquals
import org.junit.Test

/** Packed toolbar slots fill from the bottom row up and leave spare columns only at the group's open edge. */
class ComposerSlotCellTest {
    /** Start groups anchor primary slots on the bottom row and push overflow slots upward. */
    @Test
    fun startGroupFillsFromItsStartOnTheBottomRowFirst() {
        assertEquals(listOf(1 to 0, 1 to 1, 1 to 2, 0 to 0), (0 until 4).map { composerSlotCell(it, 4, 3, false) })
    }

    /** End groups keep every row, including an upper overflow row, aligned against their end. */
    @Test
    fun endGroupRowsEndAtTheGroupEndFromTheBottomUp() {
        assertEquals(listOf(0 to 1, 0 to 2), (0 until 2).map { composerSlotCell(it, 2, 3, true) })
        assertEquals(listOf(1 to 0, 1 to 1, 1 to 2, 0 to 2), (0 until 4).map { composerSlotCell(it, 4, 3, true) })
    }

    /** A degenerate column count still stacks slots bottom-up rather than dividing by zero. */
    @Test
    fun zeroColumnsStacksSlotsBottomUp() {
        assertEquals(listOf(1 to 0, 0 to 0), (0 until 2).map { composerSlotCell(it, 2, 0, false) })
    }
}
