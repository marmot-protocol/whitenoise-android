package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider

/**
 * Places the reactor card beside the reactions that opened it, the way a dropdown menu opens from its anchor.
 *
 * The anchor is the zero-size host composed just below the reaction summary. The card opens below it when it fits
 * above [bottomInsetPx], flips above the summary (clearing [summaryClearancePx]) when it fits below [topInsetPx],
 * and otherwise centers in the space between the insets. Width is the card's own, centered in the window.
 */
internal class ReactionDetailsPopupPositionProvider(
    private val topInsetPx: Int,
    private val bottomInsetPx: Int,
    private val summaryClearancePx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset =
        IntOffset(
            x = (windowSize.width - popupContentSize.width) / 2,
            y =
                reactionDetailsPopupY(
                    anchorTop = anchorBounds.top - summaryClearancePx,
                    anchorBottom = anchorBounds.bottom,
                    popupHeight = popupContentSize.height,
                    minY = topInsetPx,
                    maxBottom = windowSize.height - bottomInsetPx,
                ),
        )
}

/**
 * Below [anchorBottom] if the popup fits above [maxBottom], else above [anchorTop] if it fits below [minY],
 * else centered between them.
 */
internal fun reactionDetailsPopupY(
    anchorTop: Int,
    anchorBottom: Int,
    popupHeight: Int,
    minY: Int,
    maxBottom: Int,
): Int {
    val above = anchorTop - popupHeight
    return when {
        anchorBottom + popupHeight <= maxBottom -> anchorBottom
        above >= minY -> above
        else -> maxOf(minY + (maxBottom - minY - popupHeight) / 2, 0)
    }
}
