package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.roundToInt

private const val COMPOSER_ACTION_CENTER_BIAS = 0.5f
internal val ComposerActionRowHeight = 48.dp

/** The shared placement boundary used by both action clusters and their editor viewport. */
internal fun composerActionRowTop(
    spaceHeight: Int,
    rowHeight: Int,
    editingProgress: Float,
): Int {
    val slack = (spaceHeight - rowHeight).coerceAtLeast(0)
    val bias = COMPOSER_ACTION_CENTER_BIAS + (1f - COMPOSER_ACTION_CENTER_BIAS) * editingProgress.coerceIn(0f, 1f)
    return (slack * bias).roundToInt()
}

/** Keep the protected inline editor until at least one complete line fits above the moving toolbar. */
internal fun composerEditorViewportHeight(
    allocatedHeight: Int,
    heightAboveActions: Int,
    lineHeight: Int,
): Int =
    if (heightAboveActions >= lineHeight.coerceAtLeast(1)) {
        allocatedHeight.coerceAtMost(heightAboveActions.coerceAtLeast(0))
    } else {
        allocatedHeight
    }

/**
 * Vertical placement for the composer's action clusters, inline and trailing alike: centered with the text
 * in the resting one-line row and pinned to the bottom of the editing row, blending between the two with the
 * animated editing progress. The progress is read during placement so nothing recomposes per frame.
 */
internal class ComposerActionRowAlignment(
    /** The edge the cluster keeps: [Alignment.Start] or [Alignment.End]. */
    val horizontal: Alignment.Horizontal,
    private val topInset: () -> Int = { 0 },
    private val editingProgress: () -> Float,
) : Alignment {
    /** Places the cluster at the horizontal edge and at the progress-weighted vertical bias. */
    override fun align(
        size: IntSize,
        space: IntSize,
        layoutDirection: LayoutDirection,
    ): IntOffset {
        val x = horizontal.align(size.width, space.width, layoutDirection)
        val inset = accessoryInset(space.height, size.height)
        return IntOffset(x, inset + composerActionRowTop(space.height - inset, size.height, editingProgress()))
    }

    /** The height of the accessory above the editor, such as a reply preview, that the cluster stays below. */
    fun accessoryInset(
        spaceHeight: Int,
        rowHeight: Int,
    ): Int = topInset().coerceIn(0, (spaceHeight - rowHeight).coerceAtLeast(0))
}

/** A configured slot already owns its horizontal clearance; ordinary trailing controls retain their end gutter. */
internal fun Modifier.expandedComposerActionRow(reserveEndInset: Boolean = true): Modifier =
    composerEditActionHandoff().layout { measurable, constraints ->
        val rowHeight = ComposerActionRowHeight.roundToPx().coerceAtMost(constraints.maxHeight)
        val endInset = if (reserveEndInset) 4.dp.roundToPx() else 0
        val placeable =
            measurable.measure(
                constraints.copy(minHeight = rowHeight, maxHeight = rowHeight),
            )
        layout(placeable.width + endInset, placeable.height) {
            placeable.placeRelative(0, 0)
        }
    }

/** Default action slot width, matching the minimum height of the action row. */
internal val ComposerToolbarSlotWidth = ComposerActionRowHeight

/** Interpolates one layout-space distance without allocating an animation object. */
internal fun interpolateDp(
    start: Dp,
    end: Dp,
    fraction: Float,
): Dp = start + (end - start) * fraction

/**
 * Pixel offset that centers a pinned voice launcher overlay over its toolbar slot [target] inside
 * [parentBounds]/[parentSize], compensating for the overlay's own [alignment].
 */
internal fun composerVoiceOverlayOffset(
    target: Rect?,
    parentBounds: Rect,
    parentSize: IntSize,
    overlaySize: IntSize,
    alignment: Alignment,
    layoutDirection: LayoutDirection,
): IntOffset {
    if (target == null) return IntOffset.Zero
    val original = alignment.align(overlaySize, parentSize, layoutDirection)
    val centeredLeft = target.left + (target.width - overlaySize.width) / 2f
    return IntOffset(
        (centeredLeft - parentBounds.left).roundToInt() - original.x,
        (target.top - parentBounds.top).roundToInt() - original.y,
    )
}

/** Height of [rows] wrapped target rows with full 48 dp vertical touch separation. */
internal fun composerToolbarStackHeight(rows: Int): Dp {
    val extraRows = (rows - 1).coerceAtLeast(0)
    return ComposerShortcutTarget + ComposerShortcutTarget * extraRows
}

/** Complete wrapped rows that fit within [limit], so a scrolled toolbar always ends on a whole row. */
internal fun composerToolbarFittingRows(limit: Dp): Int {
    val extraRows = ((limit - ComposerShortcutTarget) / ComposerShortcutTarget).coerceAtLeast(0f)
    return 1 + floor(extraRows).toInt()
}
