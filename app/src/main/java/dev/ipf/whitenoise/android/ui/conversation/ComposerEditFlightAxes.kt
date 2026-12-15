package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp

/** Interpolates horizontal edges by [horizontal] and vertical edges by [vertical] to allow for keyboard clearance. */
internal fun editFlightBounds(
    source: Rect,
    target: Rect,
    horizontal: Float,
    vertical: Float,
): Rect =
    Rect(
        left = source.left + (target.left - source.left) * horizontal,
        top = source.top + (target.top - source.top) * vertical,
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
 * and the far clip move linearly, so solve for the first frame that has room for every line.
 */
internal fun editReflowStart(
    bubbleSpace: Float,
    editorSpace: Float,
    lineExtent: Float,
): Float =
    if (lineExtent <= bubbleSpace || editorSpace <= bubbleSpace) {
        EDIT_TEXT_REFLOW_PROGRESS
    } else {
        ((lineExtent - bubbleSpace) / (editorSpace - bubbleSpace)).coerceIn(EDIT_TEXT_REFLOW_PROGRESS, 1f)
    }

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
    val bottomProgress =
        when {
            sameWrap || progress >= 1f -> progress
            progress <= reflowStart -> 0f
            else -> (progress - reflowStart) / (1f - reflowStart)
        }
    return Rect(
        left = bounds.left + (viewport.left - surface.left) * progress,
        top = bounds.top + (viewport.top - surface.top) * progress,
        right = bounds.right + (viewport.right - surface.right) * progress,
        bottom = bounds.bottom + (viewport.bottom - surface.bottom) * bottomProgress,
    )
}

/** A sibling scales about its own center. Compensate so it follows the pill's center instead. */
internal fun ComposerEditSurfaceTransform.aroundPill(
    pill: Rect,
    action: Rect?,
): ComposerEditSurfaceTransform {
    if (action == null) return this
    val offset = action.center - pill.center
    return copy(
        translationX = translationX + offset.x * (scaleX - 1f),
        translationY = translationY + offset.y * (scaleY - 1f),
    )
}

internal val EditWakeTravel = 16.dp

/**
 * Move the original shell, text and clip as one while the IME wakes. Interpolation removes this offset
 * progressively on the way to the live editor. Keep both endpoints clear of a rising docked keyboard.
 */
internal fun EditFlightImeState.editWakeSource(
    source: ComposerEditSource,
    metrics: EditImeMetrics,
): ComposerEditSource {
    val canvas = if (imeCoupled) canvasCoordinates?.screenBounds() else null
    if (canvas == null) return source
    val frame = source.frameBoundsOnScreen
    // Move inward from the nearest edge. The held and measured paths skip this lead entirely.
    val direction = if (frame.center.y >= canvas.center.y) -1f else 1f
    val lead = direction * wakeTravelPx * wakeLead.value
    val offset =
        if (metrics.usesImeProjection && metrics.imeBottomPx > metrics.navBottomPx) {
            minOf(lead, canvas.bottom - metrics.imeBottomPx - frame.bottom)
        } else {
            lead
        }
    return if (offset == 0f) {
        source
    } else {
        source.copy(
            frameBoundsOnScreen = frame.translate(0f, offset),
            textBoundsOnScreen = source.textBoundsOnScreen.translate(0f, offset),
        )
    }
}
