package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.Typography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reactor card opens from the tapped reactions, aligns with the originating bubble edge (or centers on group
 * activity), scales up smoothly for large text or long names, and stays inside pane bounds and above the composer.
 */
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

    @Test
    fun logicalStartAndEndAlignWithBubbleEdgesInLtrAndRtl() {
        // Incoming LTR bubble starts at 52 (after avatar); card start edge lands flush at 52.
        assertEquals(
            52,
            reactionDetailsPopupX(
                anchorLeft = 52,
                anchorRight = 52,
                popupWidth = 264,
                alignment = ReactionDetailsHorizontalAlignment.Start,
                layoutDirection = LayoutDirection.Ltr,
                minX = 12,
                maxRight = 348,
            ),
        )
        // Outgoing LTR bubble ends at 348; card right edge lands flush at 348 (x = 84).
        assertEquals(
            84,
            reactionDetailsPopupX(
                anchorLeft = 348,
                anchorRight = 348,
                popupWidth = 264,
                alignment = ReactionDetailsHorizontalAlignment.End,
                layoutDirection = LayoutDirection.Ltr,
                minX = 12,
                maxRight = 348,
            ),
        )
        // Incoming RTL bubble starts on the right at 308 (after avatar); card right edge lands at 308 (x = 44).
        assertEquals(
            44,
            reactionDetailsPopupX(
                anchorLeft = 308,
                anchorRight = 308,
                popupWidth = 264,
                alignment = ReactionDetailsHorizontalAlignment.Start,
                layoutDirection = LayoutDirection.Rtl,
                minX = 12,
                maxRight = 348,
            ),
        )
        // Outgoing RTL bubble ends on the left at 12; card left edge lands flush at 12.
        assertEquals(
            12,
            reactionDetailsPopupX(
                anchorLeft = 12,
                anchorRight = 12,
                popupWidth = 264,
                alignment = ReactionDetailsHorizontalAlignment.End,
                layoutDirection = LayoutDirection.Rtl,
                minX = 12,
                maxRight = 348,
            ),
        )
    }

    @Test
    fun horizontalPlacementClampsWithinNarrowPhoneBounds() {
        // Incoming bubble offset past available right room clamps flush to maxRight (348 - 264 = 84).
        assertEquals(
            84,
            reactionDetailsPopupX(
                anchorLeft = 120,
                anchorRight = 120,
                popupWidth = 264,
                alignment = ReactionDetailsHorizontalAlignment.Start,
                layoutDirection = LayoutDirection.Ltr,
                minX = 12,
                maxRight = 348,
            ),
        )
        // A card wider than the available band pins safely to minX without throwing.
        assertEquals(
            12,
            reactionDetailsPopupX(
                anchorLeft = 200,
                anchorRight = 200,
                popupWidth = 400,
                alignment = ReactionDetailsHorizontalAlignment.End,
                layoutDirection = LayoutDirection.Ltr,
                minX = 12,
                maxRight = 300,
            ),
        )
    }

    @Test
    fun horizontalPlacementClampsWithinTwoPaneBounds() {
        // Two-pane detail pane [320..680] with 12 px margin clamps incoming & outgoing inside [332..668].
        val outgoingPos =
            ReactionDetailsPopupPositionProvider(
                topInsetPx = 40,
                bottomInsetPx = 40,
                summaryClearancePx = 36,
                bottomEdgePx = 700,
                horizontalSpec =
                    ReactionDetailsHorizontalSpec(
                        marginPx = 12,
                        alignment = ReactionDetailsHorizontalAlignment.End,
                        paneLeftPx = 320,
                        paneRightPx = 680,
                    ),
            ).calculatePosition(
                anchorBounds = IntRect(668, 300, 668, 300),
                windowSize = IntSize(1000, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = IntSize(264, 200),
            )
        assertEquals(IntOffset(404, 300), outgoingPos)
        // Group activity centered anchor inside two-pane clamps inside detail pane.
        val centerPos =
            ReactionDetailsPopupPositionProvider(
                topInsetPx = 40,
                bottomInsetPx = 40,
                summaryClearancePx = 36,
                bottomEdgePx = 700,
                horizontalSpec =
                    ReactionDetailsHorizontalSpec(
                        marginPx = 12,
                        alignment = ReactionDetailsHorizontalAlignment.Center,
                        paneLeftPx = 320,
                        paneRightPx = 680,
                    ),
            ).calculatePosition(
                anchorBounds = IntRect(500, 300, 500, 300),
                windowSize = IntSize(1000, 800),
                layoutDirection = LayoutDirection.Ltr,
                popupContentSize = IntSize(264, 200),
            )
        assertEquals(IntOffset(368, 300), centerPos)
    }

    @Test
    fun cardWidthStaysCompactAtDefaultScaleAndExpandsForScaledTextOrLongNames() {
        assertEquals(ReactionDetailsCompactMaxWidth, reactionDetailsCardWidth(336.dp, effectiveTextScale = 1f))
        assertTrue(reactionDetailsCardWidth(336.dp, effectiveTextScale = 1.15f) > ReactionDetailsCompactMaxWidth)
        assertEquals(336.dp, reactionDetailsCardWidth(336.dp, effectiveTextScale = 2f))
        assertEquals(
            ReactionDetailsExpandedMaxWidth,
            reactionDetailsCardWidth(600.dp, effectiveTextScale = 2f),
        )
        assertEquals(
            310.dp,
            reactionDetailsCardWidth(336.dp, effectiveTextScale = 1f, measuredContentWidth = 310.dp),
        )
        assertEquals(
            240.dp,
            reactionDetailsCardWidth(240.dp, effectiveTextScale = 1f, measuredContentWidth = 310.dp),
        )
        assertEquals(ReactionDetailsHorizontalAlignment.Start, reactionDetailsAlignmentForMessage(mine = false))
        assertEquals(ReactionDetailsHorizontalAlignment.End, reactionDetailsAlignmentForMessage(mine = true))
    }

    @Test
    fun effectiveTextScaleCombinesAppTypographyAndSystemFontScale() {
        val defaultStyle = Typography.bodyLarge
        val enlargedStyle = TextStyle(fontSize = defaultStyle.fontSize * 1.25f)
        assertEquals(1f, reactionDetailsEffectiveTextScale(defaultStyle, densityFontScale = 1f), 0.001f)
        assertEquals(1.25f, reactionDetailsEffectiveTextScale(enlargedStyle, densityFontScale = 1f), 0.001f)
        assertEquals(1.5f, reactionDetailsEffectiveTextScale(defaultStyle, densityFontScale = 1.5f), 0.001f)
        assertEquals(1.875f, reactionDetailsEffectiveTextScale(enlargedStyle, densityFontScale = 1.5f), 0.001f)
        assertEquals(1f, reactionDetailsEffectiveTextScale(defaultStyle, densityFontScale = 0.85f), 0.001f)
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
