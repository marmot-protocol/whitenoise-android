package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import dev.ipf.whitenoise.android.ui.conversation.CompactViableComposerHeight
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal val ComposerViewportHorizontalPadding = WhiteNoiseSpacing.ConversationContentInset
private const val DIRECT_SLASH_REVEAL_START = 0.45f
private const val DIRECT_SLASH_REVEAL_SPAN = 0.45f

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

/** Animates the pill minimum height between its resting 48dp row and 96dp voice review target. */
@Composable
internal fun rememberComposerPillMinHeight(voiceReviewActive: Boolean): State<Dp> =
    animateDpAsState(
        targetValue = if (voiceReviewActive) VoiceReviewTwoRowMinHeight else ComposerRestingPillMinimumHeight,
        animationSpec = voiceTween(open = voiceReviewActive),
        label = "composer pill min height",
    )

/** Applies a lazily read minimum height in layout and optionally reports the bounded available ceiling. */
internal fun Modifier.deferredMinHeight(
    minHeight: () -> Dp,
    onMaxHeight: ((Dp) -> Unit)? = null,
): Modifier =
    layout { measurable, constraints ->
        onMaxHeight?.invoke(if (constraints.hasBoundedHeight) constraints.maxHeight.toDp() else Dp.Unspecified)
        val minHeightPx = minHeight().roundToPx().coerceAtMost(constraints.maxHeight)
        val placeable = measurable.measure(constraints.copy(minHeight = maxOf(constraints.minHeight, minHeightPx)))
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }

/** Resolves the settled height budget for voice review from the pill's measured ceiling or bar headroom. */
internal fun resolveVoiceReviewSettledHeight(
    measuredMaxHeight: Dp,
    geometryAvailableHeight: Dp,
): Dp =
    when {
        measuredMaxHeight.isSpecified -> measuredMaxHeight
        geometryAvailableHeight.isSpecified ->
            (geometryAvailableHeight - ComposerOuterVerticalPadding * 2).coerceAtLeast(0.dp)
        else -> Dp.Unspecified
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
    editingLayout: Boolean,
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
        val next =
            nextDirectSlashRevealLatch(
                current = directTopLeft[0],
                previousText = previousText[0],
                text = text,
                editingLayout = editingLayout,
                editingProgress = Snapshot.withoutReadObservation { editingProgress.value },
            )
        previousText[0] = text
        directTopLeft[0] = next
    }
    val horizontalInsetProgress: () -> Float = {
        val progress = editingProgress.value
        if (!editingLayout || progress >= 1f) directTopLeft[0] = false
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
            if (!editingLayout || progress >= 1f) directTopLeft[0] = false
            val reveal = if (directTopLeft[0]) composerDirectSlashRevealAlpha(progress) else 1f
            alpha = inputContentAlpha.value * reveal
        }
    return ComposerEditorExpansionReveal(horizontalInsetProgress, editorAlphaModifier)
}

/**
 * Draw-phase alpha for a `/` command opening directly into the expanded top-left row: stays clear
 * while the compact inline action icons still occupy that height, then fades in smoothly above them.
 */
internal fun composerDirectSlashRevealAlpha(editingProgress: Float): Float =
    ((editingProgress.coerceIn(0f, 1f) - DIRECT_SLASH_REVEAL_START) / DIRECT_SLASH_REVEAL_SPAN)
        .coerceIn(0f, 1f)

/** Pure latch transition for direct top-left `/` reveal; never latches when the composer stays compact. */
internal fun nextDirectSlashRevealLatch(
    current: Boolean,
    previousText: String,
    text: String,
    editingLayout: Boolean,
    editingProgress: Float,
): Boolean =
    when {
        !editingLayout || text.isEmpty() || editingProgress >= 1f -> false
        previousText.isEmpty() && text == "/" -> true
        else -> current
    }
