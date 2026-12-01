package dev.ipf.whitenoise.android.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The speech list's peek height and its one-time reveal of the selected row (#4347). */
class SpeechChoiceRowsTest {
    /** Ten 56 px rows stacked from the top, the shape of the Speech rate list at 1x density. */
    private val rows = List(10) { index -> index * ROW until (index + 1) * ROW }

    /** An overflowing list ends [PEEK] pixels into the last row that leaves room for it. */
    @Test
    fun overflowingListEndsPartWayThroughARow() {
        // 400 / 56 puts row 7's top at 392, which has no room for the peek, so the cut falls in row 6.
        assertEquals(6 * ROW + PEEK, choiceListHeightCap(rows, BUDGET, PEEK))
    }

    /** A taller first row moves the cut with it, so the peek never collapses to a sliver. */
    @Test
    fun tallerRowsMoveTheCut() {
        val tallFirst = listOf(0 until 80) + List(9) { index -> 80 + index * ROW until 80 + (index + 1) * ROW }
        val cap = choiceListHeightCap(tallFirst, BUDGET, PEEK)
        val cutRow = tallFirst.single { cap in it }
        assertEquals(cutRow.first + PEEK, cap)
    }

    /** A list that fits, or no placed rows yet, keeps the budget. */
    @Test
    fun fittingOrUnplacedListKeepsTheBudget() {
        assertEquals(BUDGET, choiceListHeightCap(rows.take(3), BUDGET, PEEK))
        assertEquals(BUDGET, choiceListHeightCap(emptyList(), BUDGET, PEEK))
    }

    /** A list exactly one pixel taller than the budget counts as overflowing. */
    @Test
    fun onePixelOverTheBudgetOverflows() {
        val rowsJustOver = rows.take(7) + listOf(392 until 401)
        assertEquals(6 * ROW + PEEK, choiceListHeightCap(rowsJustOver, BUDGET, PEEK))
    }

    /** A selected row below the fold is centred once the capped height is laid out. */
    @Test
    fun selectedRowBelowTheFoldIsCentred() {
        val placed = rows.withIndex().associate { it.index to it.value }
        val cap = choiceListHeightCap(rows, BUDGET, PEEK)
        val row = rows[8]
        assertEquals((row.first + row.last) / 2 - cap / 2, revealScrollTarget(placed, 8, cap, BUDGET, PEEK))
    }

    /** The reveal waits while rows are unplaced or the list still has its uncapped height. */
    @Test
    fun revealWaitsForTheCappedLayout() {
        val placed = rows.withIndex().associate { it.index to it.value }
        assertNull(revealScrollTarget(null, 8, BUDGET, BUDGET, PEEK))
        assertNull(revealScrollTarget(placed, 8, BUDGET, BUDGET, PEEK))
        assertNull(revealScrollTarget(placed, 8, 0, BUDGET, PEEK))
    }

    /** A selected row already in full view, or a list that fits, needs no scroll. */
    @Test
    fun visibleRowOrFittingListNeedsNoScroll() {
        val placed = rows.withIndex().associate { it.index to it.value }
        val cap = choiceListHeightCap(rows, BUDGET, PEEK)
        assertEquals(NO_REVEAL_SCROLL, revealScrollTarget(placed, 2, cap, BUDGET, PEEK))
        val short = rows.take(3).withIndex().associate { it.index to it.value }
        assertEquals(NO_REVEAL_SCROLL, revealScrollTarget(short, 2, 168, BUDGET, PEEK))
    }

    /** A list that fits its content but gets a shorter viewport from a short dialog still reveals the row. */
    @Test
    fun shortViewportStillRevealsTheSelectedRow() {
        val short = rows.take(3).withIndex().associate { it.index to it.value }
        val row = rows[2]
        assertEquals((row.first + row.last) / 2 - 112 / 2, revealScrollTarget(short, 2, 112, BUDGET, PEEK))
    }

    private companion object {
        const val ROW = 56
        const val BUDGET = 400
        const val PEEK = 36
    }
}
