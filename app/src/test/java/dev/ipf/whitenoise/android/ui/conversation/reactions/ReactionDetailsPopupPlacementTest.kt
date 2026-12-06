package dev.ipf.whitenoise.android.ui.conversation.reactions

import org.junit.Assert.assertEquals
import org.junit.Test

/** The reactor card opens from the tapped reactions and stays between the system bars. */
class ReactionDetailsPopupPlacementTest {
    @Test
    fun opensBelowTheReactionsWhenItFits() = assertEquals(300, y(anchorTop = 264, popupHeight = 300))

    @Test
    fun flipsAboveTheReactionsNearTheComposer() = assertEquals(300, y(anchorTop = 600, popupHeight = 300))

    @Test
    fun centersBetweenTheBarsWhenNeitherSideFits() = assertEquals(140, y(anchorTop = 300, popupHeight = 500))

    @Test
    fun neverStartsAboveTheWindow() = assertEquals(0, y(anchorTop = 100, popupHeight = 900))

    /** A 36 px summary above the anchor in a window whose usable band runs from 40 to 740. */
    private fun y(
        anchorTop: Int,
        popupHeight: Int,
    ): Int =
        reactionDetailsPopupY(
            anchorTop = anchorTop,
            anchorBottom = anchorTop + 36,
            popupHeight = popupHeight,
            minY = 40,
            maxBottom = 740,
        )
}
