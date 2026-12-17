package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.util.lerp

/** Interpolates horizontal edges by [horizontal] and vertical edges by [vertical] to allow for keyboard clearance. */
internal fun editFlightBounds(
    source: Rect,
    target: Rect,
    horizontal: Float,
    vertical: Float,
    heightProgress: Float = vertical,
): Rect =
    Rect(
        left = source.left + (target.left - source.left) * horizontal,
        top =
            source.top + (target.top - source.top) * vertical +
                (source.height - target.height) * (heightProgress - vertical),
        right = source.right + (target.right - source.right) * horizontal,
        bottom = source.bottom + (target.bottom - source.bottom) * vertical,
    )

/**
 * A keyboard can advance several frames before a tween gets its first tick. For an upward
 * flight the live composer bottom bounds the visible space. Move the entire picture together
 * when that edge catches it, keeping text reflow and the editor reveal on the flight clock.
 */
internal fun editVerticalProgress(
    source: Rect,
    projected: Rect,
    live: Rect,
    progress: Float,
): Float {
    val distance = source.bottom - projected.bottom
    if (distance <= 0f || live.bottom < projected.bottom) return progress
    val clearance = (source.bottom - live.bottom) / distance
    return maxOf(progress, clearance.coerceIn(0f, 1f))
}

/**
 * Follow the moving shell edge with the original padding while the editor is still a one-line draft.
 * Only interpolate to the measured editor inset once the flight starts. The trailing edge anchors RTL.
 */
internal fun editTextAnchorX(
    sourceFrame: Rect,
    sourceText: Rect,
    targetFrame: Rect,
    targetEditor: Rect,
    bounds: Rect,
    rightAnchored: Boolean,
    progress: Float,
): Float {
    /** Uses the same text anchor edge for the source, moving bubble and editor. */
    fun edge(rect: Rect) = if (rightAnchored) rect.right else rect.left
    val padding = lerp(edge(sourceText) - edge(sourceFrame), edge(targetEditor) - edge(targetFrame), progress)
    return edge(bounds) + padding
}

/**
 * A line can be longer in the editor even when the editor uses fewer lines. The text anchor
 * and the far clip move linearly. Wait for room unless a shrinking shell needs to fit the line sooner.
 */
internal fun editReflowStart(
    bubbleSpace: Float,
    editorSpace: Float,
    lineExtent: Float,
    shrinking: Boolean = false,
): Float =
    if (shrinking || lineExtent <= bubbleSpace || editorSpace <= bubbleSpace) {
        EDIT_TEXT_REFLOW_PROGRESS
    } else {
        ((lineExtent - bubbleSpace) / (editorSpace - bubbleSpace)).coerceIn(EDIT_TEXT_REFLOW_PROGRESS, 1f)
    }

/** Follow the original text inset while the moving shell still holds the old line breaks. */
internal fun ComposerEditSource.editTextOrigin(
    targetSurface: Rect,
    targetEditor: Rect,
    bounds: Rect,
    progress: Float,
    heightProgress: Float,
    sameWrapEditor: TextLayoutResult?,
): Offset {
    val origin = frameBoundsOnScreen
    val anchorX =
        editTextAnchorX(
            origin,
            textBoundsOnScreen,
            targetSurface,
            targetEditor,
            bounds,
            paragraphDirection == ResolvedTextDirection.Rtl,
            progress,
        )
    val inset = lerp(textBoundsOnScreen.top - origin.top, targetEditor.top - targetSurface.top, heightProgress)
    // A compact preview can resolve the paragraph against the UI direction, while the
    // wider editor follows the content. Equal line breaks alone do not imply equal alignment.
    val shift = if (sameWrapEditor == null) 0f else lineAnchorShift(sameWrapEditor)
    return Offset(anchorX + shift * progress, bounds.top + inset)
}

/** Match the measured line inside the editor without moving the first preview frame. */
private fun ComposerEditSource.lineAnchorShift(editor: TextLayoutResult): Float {
    if (layout.lineCount != 1 || editor.lineCount != 1) return 0f
    return if (paragraphDirection == ResolvedTextDirection.Rtl) {
        (editor.getLineRight(0) - editor.size.width) - (layout.getLineRight(0) - layout.size.width)
    } else {
        editor.getLineLeft(0) - layout.getLineLeft(0)
    }
}

/** Keep the old lines above a fast keyboard. Only shrink the shell and its text inset after rewrapping. */
internal fun editHeightProgress(
    source: Rect,
    target: Rect,
    horizontal: Float,
    vertical: Float,
    reflowStart: Float?,
): Float =
    if (reflowStart != null && target.height < source.height) {
        minOf(vertical, afterEditReflow(horizontal, reflowStart))
    } else {
        vertical
    }

/** At full width the native editor owns the frame, including an edge-to-edge line that reflows at 1. */
private fun afterEditReflow(
    progress: Float,
    start: Float,
): Float =
    when {
        progress >= 1f -> 1f
        progress <= start -> 0f
        else -> (progress - start) / (1f - start)
    }

/** Rewrap once, when the moving viewport can fit the editor lines. */
internal fun useEditorWrapping(
    sameWrap: Boolean,
    progress: Float,
    reflowStart: Float = EDIT_TEXT_REFLOW_PROGRESS,
): Boolean = !sameWrap && progress >= reflowStart

internal fun sameLineWrapping(
    source: TextLayoutResult,
    destination: TextLayoutResult?,
): Boolean =
    destination == null ||
        (
            destination.layoutInput.text.text == source.layoutInput.text.text &&
                destination.lineCount == source.lineCount &&
                (0 until source.lineCount).all { line ->
                    destination.getLineStart(line) == source.getLineStart(line) &&
                        destination.getLineEnd(line, visibleEnd = true) == source.getLineEnd(line, visibleEnd = true)
                }
        )

/** Animate the clipping insets inside the moving shell, never toward a stationary editor across the screen. */
internal fun editTextViewport(
    bounds: Rect,
    surface: Rect,
    viewport: Rect,
    progress: Float,
    sameWrap: Boolean = true,
    reflowStart: Float = EDIT_TEXT_REFLOW_PROGRESS,
): Rect {
    // When the editor needs fewer lines, its toolbar would cut through the old last line.
    // Keep the full shell until reflow, then close the clip to the measured viewport.
    val verticalClip = if (sameWrap) progress else afterEditReflow(progress, reflowStart)
    return Rect(
        left = bounds.left + (viewport.left - surface.left) * progress,
        top = bounds.top + (viewport.top - surface.top) * verticalClip,
        right = bounds.right + (viewport.right - surface.right) * progress,
        bottom = bounds.bottom + (viewport.bottom - surface.bottom) * verticalClip,
    )
}
