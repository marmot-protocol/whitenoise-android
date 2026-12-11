package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private const val COMPOSER_ACTION_CENTER_BIAS = 0.5f
private const val HORIZONTAL_INSET_SEARCH_STEPS = 10
private const val HORIZONTAL_INSET_EDGE_EPSILON = 1e-4f
private const val ACTION_ROW_ICON_INSET_DIVISOR = 4
private const val DIRECT_SLASH_REVEAL_START = 0.45f
private const val DIRECT_SLASH_REVEAL_SPAN = 0.45f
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
    layout { measurable, constraints ->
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
                val mid = (lo + hi) * COMPOSER_ACTION_CENTER_BIAS
                if (heightAbove(mid) < clearLine) lo = mid else hi = mid
            }
            if (hi >= 1f - HORIZONTAL_INSET_EDGE_EPSILON) 1f else ((p - hi) / (1f - hi)).coerceIn(0f, 1f)
        }
    }
}

/** Density-aware overload that computes horizontal inset progress from composer dp constants. */
@Suppress("LongParameterList")
internal fun androidx.compose.ui.unit.Density.composerHorizontalInsetProgressDp(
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

/** Applies a lazily read minimum height in the layout pass so animating height never recomposes callers. */
internal fun Modifier.deferredMinHeight(minHeight: () -> Dp): Modifier =
    layout { measurable, constraints ->
        val minHeightPx = minHeight().roundToPx().coerceAtMost(constraints.maxHeight)
        val placeable = measurable.measure(constraints.copy(minHeight = maxOf(constraints.minHeight, minHeightPx)))
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

/** Clips the automatic composer editor height above the moving action row without recomposing per frame. */
@Suppress("LongParameterList")
internal fun Modifier.composerAutomaticTextHeight(
    enabled: Boolean,
    animatedTextHeight: () -> Int,
    editingProgress: () -> Float,
    topInset: Dp,
    compactBottomInset: Dp,
    expandedBottomInset: Dp,
    extraControlsHeight: Dp,
    firstLineHeightPx: Int,
    onHeightBounds: (IntRange) -> Unit,
): Modifier =
    if (!enabled) {
        this
    } else {
        layout { measurable, constraints ->
            onHeightBounds(constraints.minHeight..constraints.maxHeight)
            val height = animatedTextHeight().coerceIn(constraints.minHeight, constraints.maxHeight)
            val progress = editingProgress()
            val topInsetPx = topInset.roundToPx()
            val expandedBottom = expandedBottomInset + extraControlsHeight
            val bottomInsetPx = interpolateDp(compactBottomInset, expandedBottom, progress).roundToPx()
            val rowHeight = ComposerActionRowHeight.roundToPx()
            val heightAbove =
                composerActionRowTop(maxOf(rowHeight, height + topInsetPx + bottomInsetPx), rowHeight, progress) -
                    extraControlsHeight.roundToPx() - topInsetPx
            val viewport = composerEditorViewportHeight(height, heightAbove, firstLineHeightPx)
            val child = measurable.measure(constraints.copy(minHeight = viewport, maxHeight = viewport))
            layout(constraints.maxWidth, height) { child.placeRelative(0, 0) }
        }
    }

/**
 * Draw-phase alpha for a `/` command opening directly into the expanded top-left row: stays clear
 * while the compact inline action icons still occupy that height, then fades in smoothly above them.
 */
internal fun composerDirectSlashRevealAlpha(editingProgress: Float): Float =
    ((editingProgress.coerceIn(0f, 1f) - DIRECT_SLASH_REVEAL_START) / DIRECT_SLASH_REVEAL_SPAN)
        .coerceIn(0f, 1f)

/**
 * Coordinates horizontal editor inset and draw-phase text alpha while the composer unfolds from
 * its resting one-line row. Opening `/` from an empty resting row skips the middle inline slot
 * and reveals `/` directly at its expanded top-left margin as the top row opens above the toolbar.
 */
internal class ComposerEditorExpansionReveal(
    val horizontalInsetProgress: () -> Float,
    val editorAlphaModifier: Modifier,
)

/** Remembers zero-recomposition horizontal inset and direct top-left `/` reveal for the composer editor. */
@Composable
@Suppress("LongParameterList", "CyclomaticComplexMethod")
internal fun rememberComposerEditorExpansionReveal(
    scrollOwnerKey: Any?,
    text: String,
    usesAnimatedTextHeight: Boolean,
    editingProgress: State<Float>,
    animatedTextHeight: State<Int>,
    textHeightBounds: State<IntRange>,
    firstLineHeightPx: Int,
    topInset: Dp,
    compactBottomInset: Dp,
    expandedBottomInset: Dp,
    extraControlsHeight: Dp,
    inputContentAlpha: State<Float>,
): ComposerEditorExpansionReveal {
    val density = LocalDensity.current
    val previousText = remember(scrollOwnerKey) { arrayOf(text) }
    val directTopLeft = remember(scrollOwnerKey) { booleanArrayOf(false) }
    SideEffect {
        val prior = previousText[0]
        if (prior != text) {
            previousText[0] = text
            directTopLeft[0] =
                when {
                    text.isEmpty() -> false
                    prior.isEmpty() && text == "/" -> Snapshot.withoutReadObservation { editingProgress.value } < 1f
                    else -> directTopLeft[0]
                }
        }
    }
    val horizontalInsetProgress: () -> Float = {
        val progress = editingProgress.value
        if (progress >= 1f) directTopLeft[0] = false
        when {
            directTopLeft[0] -> 1f
            !usesAnimatedTextHeight -> progress
            else ->
                with(density) {
                    composerHorizontalInsetProgressDp(
                        progress,
                        animatedTextHeight.value.coerceIn(textHeightBounds.value),
                        firstLineHeightPx,
                        topInset,
                        compactBottomInset,
                        expandedBottomInset,
                        extraControlsHeight,
                    )
                }
        }
    }
    val editorAlphaModifier =
        Modifier.graphicsLayer {
            val progress = editingProgress.value
            if (progress >= 1f) directTopLeft[0] = false
            val reveal = if (directTopLeft[0]) composerDirectSlashRevealAlpha(progress) else 1f
            alpha = inputContentAlpha.value * reveal
        }
    return ComposerEditorExpansionReveal(horizontalInsetProgress, editorAlphaModifier)
}
