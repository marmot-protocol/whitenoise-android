package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect

/** Share of the bubble's horizontal morph that the chrome lead-in clock drives before the keyboard rises. */
internal const val EDIT_LEAD_IN_HORIZONTAL_FRACTION = 0.55f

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

/**
 * A keyboard can advance several frames before a tween gets its first tick. For an upward
 * flight the live composer bottom bounds the visible space. Move the entire picture together
 * when that edge catches it, leaving the independent text reflow and reveal clocks intact.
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
