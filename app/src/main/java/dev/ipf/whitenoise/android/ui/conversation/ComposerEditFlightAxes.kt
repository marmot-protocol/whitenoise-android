package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp

/** Share of the bubble's horizontal morph that the chrome lead-in clock drives before the keyboard rises. */
internal const val EDIT_LEAD_IN_HORIZONTAL_FRACTION = 0.3f

/**
 * Horizontal morph progress for the bubble shell, corner radius, fill and text column. It starts on
 * frame 0 from the chrome lead-in clock, so the bubble visibly widens toward the composer at once
 * while its vertical descent waits for the keyboard, and it reaches 1 together with [flightProgress].
 */
internal fun editHorizontalProgress(
    flightProgress: Float,
    chromeDismissProgress: Float,
): Float {
    val lead = chromeDismissProgress.coerceIn(0f, 1f) * EDIT_LEAD_IN_HORIZONTAL_FRACTION
    return 1f - (1f - lead) * (1f - flightProgress.coerceIn(0f, 1f))
}

/** Interpolates horizontal edges by [horizontal] and vertical edges by [vertical] so each axis has its own clock. */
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

private val WakeTravel = 16.dp

/**
 * Move the original shell, text and clip as one while the IME wakes. Interpolation removes this offset
 * progressively on the way to the live editor. Keep both endpoints clear of a rising docked keyboard.
 */
internal fun DrawScope.editWakeSource(
    source: ComposerEditSource,
    ime: EditFlightImeState,
    metrics: EditImeMetrics,
    canvasTop: Float,
): ComposerEditSource {
    if (!ime.imeCoupled) return source
    val frame = source.frameBoundsOnScreen
    val travel = WakeTravel.toPx()
    val direction = if (frame.top - canvasTop >= travel) -1f else 1f
    val lead = direction * travel * ime.wakeLead.value
    val offset =
        if (metrics.usesImeProjection && metrics.imeStartedRising) {
            minOf(lead, canvasTop + size.height - metrics.imeBottomPx - frame.bottom)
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
