@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isFinite
import dev.ipf.whitenoise.android.ui.conversation.resolveAutomaticComposerCeiling

internal const val COMPOSER_SUGGESTIONS_SLOT = "composer-suggestions"

/** Editor ceiling inside [ComposerContentLayout] after subtracting vertical outer padding. */
internal fun automaticEditorContentCeiling(
    maximumComposerHeight: Dp,
    editorLineHeight: Dp,
): Dp =
    (
        resolveAutomaticComposerCeiling(
            maximumComposerHeight,
            measuredEditorLineHeight = editorLineHeight,
        ) - ComposerOuterVerticalPadding * 2
    ).coerceAtLeast(0.dp)

/**
 * Keeps the final editor child usable within its automatic ceiling while allowing the optional
 * suggestions slot to use the remaining post-inset height above the active composer and IME (#5201).
 * Long drafts still leave a one-row suggestion viewport where their minimum chrome fits, and manual
 * expansion fills the editor's remaining height.
 */
@Composable
internal fun ComposerContentLayout(
    modifier: Modifier,
    fillEditorHeight: Boolean,
    minimumEditorHeight: Dp,
    maximumEditorHeight: () -> Dp = { Dp.Infinity },
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val spacing = 8.dp.roundToPx()
        val suggestions = measurables.indexOfFirst { it.layoutId == COMPOSER_SUGGESTIONS_SLOT }
        val editor = measurables.lastIndex
        val placeables = arrayOfNulls<Placeable>(measurables.size)
        val editorCeiling = resolveEditorCeilingPx(constraints.maxHeight, fillEditorHeight, maximumEditorHeight())
        var usedHeight = 0
        var visibleCount = 0

        // Required status chrome precedes the editor, with the same priority it had in Column.
        for (index in measurables.indices.filter { it != suggestions && it != editor }) {
            val gap = if (visibleCount > 0) spacing else 0
            val available = (editorCeiling - usedHeight - gap).coerceAtLeast(0)
            val placeable = measurables[index].measure(constraints.copy(minHeight = 0, maxHeight = available))
            placeables[index] = placeable
            if (placeable.height > 0) {
                usedHeight += gap + placeable.height
                visibleCount++
            }
        }
        val editorGap = if (visibleCount > 0) spacing else 0
        val availableEditorHeight = (editorCeiling - usedHeight - editorGap).coerceAtLeast(0)
        val suggestionReserve =
            if (suggestions >= 0) {
                suggestionReservePx(
                    maxHeightPx = constraints.maxHeight,
                    editorCeilingPx = editorCeiling,
                    availableEditorHeightPx = availableEditorHeight,
                    minimumEditorHeight = minimumEditorHeight,
                    spacingPx = spacing,
                )
            } else {
                0
            }
        val editorHeight = availableEditorHeight - suggestionReserve
        val editorPlaceable =
            measurables[editor].measure(
                constraints.copy(minHeight = if (fillEditorHeight) editorHeight else 0, maxHeight = editorHeight),
            )
        placeables[editor] = editorPlaceable
        usedHeight += editorGap + editorPlaceable.height
        if (editorPlaceable.height > 0) visibleCount++
        if (suggestions >= 0) {
            val gap = if (visibleCount > 0) spacing else 0
            val available = (constraints.maxHeight - usedHeight - gap).coerceAtLeast(0)
            val placeable = measurables[suggestions].measure(constraints.copy(minHeight = 0, maxHeight = available))
            placeables[suggestions] = placeable
            if (placeable.height > 0) usedHeight += gap + placeable.height
        }
        val children = placeables.filterNotNull()
        layout(
            constraints.constrainWidth(children.maxOfOrNull { it.width } ?: 0),
            constraints.constrainHeight(usedHeight),
        ) {
            placeComposerChildren(children, spacing)
        }
    }
}

/**
 * 56dp list row plus the surface's 8dp padding. Spare space above the editor ceiling satisfies this
 * reserve first; shorter viewports still carve one row above [minimumEditorHeight].
 */
private fun Density.suggestionReservePx(
    maxHeightPx: Int,
    editorCeilingPx: Int,
    availableEditorHeightPx: Int,
    minimumEditorHeight: Dp,
    spacingPx: Int,
): Int {
    val extraAboveCeiling = (maxHeightPx - editorCeilingPx).coerceAtLeast(0)
    val needed = (64.dp.roundToPx() + spacingPx - extraAboveCeiling).coerceAtLeast(0)
    return minOf(needed, (availableEditorHeightPx - minimumEditorHeight.roundToPx()).coerceAtLeast(0))
}

private fun Density.resolveEditorCeilingPx(
    maxHeightPx: Int,
    fillEditorHeight: Boolean,
    maximumEditorHeight: Dp,
): Int =
    if (fillEditorHeight || !maximumEditorHeight.isFinite) {
        maxHeightPx
    } else {
        minOf(maxHeightPx, maximumEditorHeight.roundToPx())
    }

/** Places only visible slots in their original order, without gaps for an empty suggestion viewport. */
private fun Placeable.PlacementScope.placeComposerChildren(
    children: List<Placeable>,
    spacing: Int,
) {
    var y = 0
    var placed = false
    children.forEach { child ->
        if (child.height > 0) {
            if (placed) y += spacing
            child.placeRelative(0, y)
            y += child.height
            placed = true
        }
    }
}
