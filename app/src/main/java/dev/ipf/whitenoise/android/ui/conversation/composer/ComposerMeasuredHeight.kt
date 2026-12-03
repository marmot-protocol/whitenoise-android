package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.CompactViableComposerHeight

internal val ComposerViewportHorizontalPadding = 16.dp

/** Leaves room above a composer when its current viewport can still fit the expanded controls. */
internal fun composerHeightAfterPane(
    heightWithoutPane: Dp,
    paneHeight: Dp,
): Dp {
    val remainder = heightWithoutPane - paneHeight
    // The outer 6dp padding completes the 24dp top gap. Short viewports keep that gap for the editor.
    val topGap = if (remainder - 18.dp >= CompactViableComposerHeight) 18.dp else 0.dp
    return (remainder - topGap).coerceAtLeast(44.dp)
}

/** Resolves an animated viewport in measurement, as either a fixed height or an upper bound. */
internal fun Modifier.composerMeasuredHeight(
    exact: Boolean,
    height: Density.() -> Dp,
): Modifier =
    layout { measurable, constraints ->
        val limit = height().roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
        val minimum = if (exact) limit else constraints.minHeight
        val placeable = measurable.measure(constraints.copy(minHeight = minimum, maxHeight = limit))
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

/** Observes only the resulting height while a transition needs a layout destination. */
@Composable
internal fun rememberComposerTransitionHeight(
    active: Boolean,
    resolveHeight: () -> Float,
): Float =
    if (active) {
        remember(resolveHeight) { derivedStateOf(structuralEqualityPolicy(), resolveHeight) }.value
    } else {
        0f
    }
