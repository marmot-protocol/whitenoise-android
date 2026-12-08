package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider

/**
 * Places the reactor card beside the reactions that opened it, the way a dropdown menu opens from its anchor.
 *
 * The anchor is the zero-size host composed just below the reaction summary. The card opens below it when it fits
 * above the safe bottom, flips above the summary (clearing [summaryClearancePx]) when it fits below [topInsetPx],
 * and otherwise sits in the space between them. The safe bottom is [bottomEdgePx] when the conversation reports
 * where its composer starts, else [bottomInsetPx] above the window's bottom. Width is the card's own, centered.
 */
internal class ReactionDetailsPopupPositionProvider(
    private val topInsetPx: Int,
    private val bottomInsetPx: Int,
    private val summaryClearancePx: Int,
    private val bottomEdgePx: Int? = null,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val windowBottom = windowSize.height - bottomInsetPx
        return IntOffset(
            x = (windowSize.width - popupContentSize.width) / 2,
            y =
                reactionDetailsPopupY(
                    anchorTop = anchorBounds.top - summaryClearancePx,
                    anchorBottom = anchorBounds.bottom,
                    popupHeight = popupContentSize.height,
                    minY = topInsetPx,
                    maxBottom = bottomEdgePx?.coerceAtMost(windowBottom) ?: windowBottom,
                ),
        )
    }
}

/**
 * Below [anchorBottom] if the popup fits above [maxBottom], else above [anchorTop] if it fits between [minY] and
 * [maxBottom], else centered between them, keeping its top at or below [minY] when it is taller than that band.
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
        above >= minY && anchorTop <= maxBottom -> above
        else -> maxOf(minY + (maxBottom - minY - popupHeight) / 2, minY)
    }
}

/** Where the reactor card goes and the tallest it may be, so a card that fits nowhere still stays on screen. */
internal class ReactionDetailsPlacement(
    val provider: ReactionDetailsPopupPositionProvider,
    val maxHeight: Dp,
)

/** Keeps the card [margin] inside the system bars and the conversation's bottom chrome, clearing [summaryClearance]. */
@Composable
internal fun rememberReactionDetailsPlacement(
    margin: Dp,
    summaryClearance: Dp,
): ReactionDetailsPlacement {
    val density = LocalDensity.current
    val top = WindowInsets.statusBars.getTop(density) + with(density) { margin.roundToPx() }
    val bottomInset = WindowInsets.navigationBars.getBottom(density) + with(density) { margin.roundToPx() }
    val bottomEdge = LocalReactionDetailsBottomEdge.current?.windowY?.minus(with(density) { margin.roundToPx() })
    val windowHeight = LocalWindowInfo.current.containerSize.height
    return remember(density, top, bottomInset, bottomEdge, windowHeight) {
        val provider =
            ReactionDetailsPopupPositionProvider(
                topInsetPx = top,
                bottomInsetPx = bottomInset,
                summaryClearancePx = with(density) { summaryClearance.roundToPx() },
                bottomEdgePx = bottomEdge,
            )
        val maxHeight = with(density) { reactionDetailsBandHeight(top, bottomEdge, windowHeight - bottomInset).toDp() }
        ReactionDetailsPlacement(provider, maxHeight)
    }
}

/**
 * The height between [top] and the safe bottom: [bottomEdge] when the conversation reports one, capped at
 * [windowBottom]. The card is held to it even when it is short, so it never covers the composer.
 */
internal fun reactionDetailsBandHeight(
    top: Int,
    bottomEdge: Int?,
    windowBottom: Int,
): Int = ((bottomEdge?.coerceAtMost(windowBottom) ?: windowBottom) - top).coerceAtLeast(0)
