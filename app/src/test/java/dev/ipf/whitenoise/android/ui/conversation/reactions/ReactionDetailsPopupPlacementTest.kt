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

    @Test
    fun reactionsUnderTheComposerCenterTheCardAboveIt() {
        // Reactions from 564 to 600 sit under a composer at 520, so opening above them would end the card at 564.
        assertEquals(180, y(anchorTop = 564, popupHeight = 200, maxBottom = 520))
    }

    @Test
    fun aCardOpeningAboveWrappedReactionsClearsEveryRow() {
        // Two 48 px rows of chips end at the host's y 600; the card ends at 504, where the first row starts.
        val position = position(composerTop = 620, summaryClearance = 96, hostY = 600)
        assertEquals(IntOffset(80, 304), position)
    }

    /** A 200 px card under a [summaryClearance] summary whose host sits at [hostY] in an 800 px window. */
    private fun position(
        composerTop: Int?,
        summaryClearance: Int = 36,
        hostY: Int = 450,
    ): IntOffset =
        ReactionDetailsPopupPositionProvider(
            topInsetPx = 40,
            bottomInsetPx = 40,
            summaryClearancePx = summaryClearance,
            bottomEdgePx = composerTop,
        ).calculatePosition(
            anchorBounds = IntRect(180, hostY, 180, hostY),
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
