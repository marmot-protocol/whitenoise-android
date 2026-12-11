package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlin.math.roundToInt

private const val HORIZONTAL_INSET_CENTER_BIAS = 0.5f
private const val HORIZONTAL_INSET_SEARCH_STEPS = 10
private const val HORIZONTAL_INSET_EDGE_EPSILON = 1e-4f
private const val ACTION_ROW_ICON_INSET_DIVISOR = 4

/**
 * Reads animated composer insets during measurement, preserving unbounded parent dimensions.
 * Subtracting from Constraints.Infinity would turn the sentinel into an unrepresentable finite size.
 */
internal fun Modifier.deferredPadding(
    start: () -> Dp = { 0.dp },
    top: () -> Dp = { 0.dp },
    end: () -> Dp = { 0.dp },
    bottom: () -> Dp = { 0.dp },
): Modifier =
    layout { measurable, constraints ->
        val startPx = start().roundToPx()
        val topPx = top().roundToPx()
        val endPx = end().roundToPx()
        val bottomPx = bottom().roundToPx()
        val horizontal = startPx + endPx
        val vertical = topPx + bottomPx
        val placeable = measurable.measure(constraints.offset(-horizontal, -vertical))
        val width = constraints.constrainWidth(placeable.width + horizontal)
        val height = constraints.constrainHeight(placeable.height + vertical)
        layout(width, height) {
            placeable.placeRelative(startPx, topPx)
        }
    }

/**
 * Remaps [editingProgress] into horizontal inset progress once vertical clearance above the moving
 * action row reaches the text line, avoiding a 1-frame horizontal teleport when switching out of inline.
 */
@Suppress("LongParameterList")
internal fun composerHorizontalInsetProgress(
    editingProgress: Float,
    allocatedHeightPx: Int,
    lineHeightPx: Int,
    topInsetPx: Int,
    compactBottomInsetPx: Int,
    expandedBottomInsetPx: Int,
    extraControlsHeightPx: Int,
    actionRowHeightPx: Int,
): Float {
    val p = editingProgress.coerceIn(0f, 1f)

    fun heightAbove(progress: Float): Int {
        val bottom = compactBottomInsetPx + ((expandedBottomInsetPx - compactBottomInsetPx) * progress).roundToInt()
        val boxHeight = maxOf(actionRowHeightPx, allocatedHeightPx + topInsetPx + bottom)
        return composerActionRowTop(boxHeight, actionRowHeightPx, progress) - extraControlsHeightPx - topInsetPx
    }
    val minLine = lineHeightPx.coerceAtLeast(1)
    val iconInset = actionRowHeightPx / ACTION_ROW_ICON_INSET_DIVISOR
    val clearLine = minOf(minLine, (heightAbove(1f) - iconInset).coerceAtLeast(minLine / 2))
    return when {
        p <= 0f || heightAbove(p) < clearLine -> 0f
        p >= 1f -> 1f
        heightAbove(0f) >= clearLine -> p
        else -> {
            var lo = 0f
            var hi = p
            repeat(HORIZONTAL_INSET_SEARCH_STEPS) {
                val mid = (lo + hi) * HORIZONTAL_INSET_CENTER_BIAS
                if (heightAbove(mid) < clearLine) lo = mid else hi = mid
            }
            if (hi >= 1f - HORIZONTAL_INSET_EDGE_EPSILON) 1f else ((p - hi) / (1f - hi)).coerceIn(0f, 1f)
        }
    }
}

/** Density-aware overload that computes horizontal inset progress from composer dp constants. */
@Suppress("LongParameterList")
internal fun Density.composerHorizontalInsetProgressDp(
    editingProgress: Float,
    allocatedHeightPx: Int,
    lineHeightPx: Int,
    topInset: Dp,
    compactBottomInset: Dp,
    expandedBottomInset: Dp,
    extraControlsHeight: Dp,
): Float =
    composerHorizontalInsetProgress(
        editingProgress = editingProgress,
        allocatedHeightPx = allocatedHeightPx,
        lineHeightPx = lineHeightPx,
        topInsetPx = topInset.roundToPx(),
        compactBottomInsetPx = compactBottomInset.roundToPx(),
        expandedBottomInsetPx = (expandedBottomInset + extraControlsHeight).roundToPx(),
        extraControlsHeightPx = extraControlsHeight.roundToPx(),
        actionRowHeightPx = ComposerActionRowHeight.roundToPx(),
    )
