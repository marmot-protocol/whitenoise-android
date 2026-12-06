package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

/** The reactor card opens from the tapped reactions and stays between the system bars and above the composer. */
class ReactionDetailsPopupPlacementTest {
    @Test
    fun opensBelowTheReactionsWhenItFits() = assertEquals(300, y(anchorTop = 264, popupHeight = 300))

    @Test
    fun flipsAboveTheReactionsNearTheComposer() = assertEquals(300, y(anchorTop = 600, popupHeight = 300))

    @Test
    fun centersBetweenTheBarsWhenNeitherSideFits() = assertEquals(140, y(anchorTop = 300, popupHeight = 500))

    @Test
    fun aTallerCardStartsAtTheTopOfTheBand() = assertEquals(40, y(anchorTop = 100, popupHeight = 900))

    @Test
    fun aShortBandStillEndsAboveTheComposer() {
        // An 80 px band between the status bar margin (40) and the composer (120): the capped card ends at 120.
        val height = reactionDetailsBandHeight(top = 40, bottomEdge = 120, windowBottom = 760)
        assertEquals(80, height)
        assertEquals(120, y(anchorTop = 100, popupHeight = height, maxBottom = 120) + height)
    }

    @Test
    fun theBandUsesTheWindowBottomWithoutAComposer() {
        assertEquals(720, reactionDetailsBandHeight(top = 40, bottomEdge = null, windowBottom = 760))
    }

    @Test
    fun flipsAboveRatherThanCoverTheComposer() {
        // Below the reactions the card would end at 650, past a composer that starts at 600.
        assertEquals(IntOffset(80, 214), position(composerTop = 600))
    }

    @Test
    fun opensBelowWhereNoComposerIsReported() = assertEquals(IntOffset(80, 450), position(composerTop = null))

    /** A 200 px card under a 36 px summary whose host sits at y 450 in an 800 px window with a 40 px bottom inset. */
    private fun position(composerTop: Int?): IntOffset =
        ReactionDetailsPopupPositionProvider(
            topInsetPx = 40,
            bottomInsetPx = 40,
            summaryClearancePx = 36,
            bottomEdgePx = composerTop,
        ).calculatePosition(
            anchorBounds = IntRect(180, 450, 180, 450),
            windowSize = IntSize(360, 800),
            layoutDirection = LayoutDirection.Ltr,
            popupContentSize = IntSize(200, 200),
        )

    /** A 36 px summary above the anchor in a window whose usable band runs from 40 to [maxBottom]. */
    private fun y(
        anchorTop: Int,
        popupHeight: Int,
        maxBottom: Int = 740,
    ): Int =
        reactionDetailsPopupY(
            anchorTop = anchorTop,
            anchorBottom = anchorTop + 36,
            popupHeight = popupHeight,
            minY = 40,
            maxBottom = maxBottom,
        )
}
