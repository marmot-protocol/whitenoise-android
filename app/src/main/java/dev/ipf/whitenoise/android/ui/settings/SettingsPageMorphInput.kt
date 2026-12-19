package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/** Paint alpha for the incoming body during an active contour transition. */
internal fun SettingsPageMorph.openingBodyAlpha(
    time: Float,
    showNativeBody: Boolean,
    borderlessEntry: Boolean,
): Float =
    if (!showNativeBody || borderlessEntry || isEnteringFromOrigin) {
        1f
    } else {
        settingsPageHandoffAlpha(opening, time, true)
    }

/**
 * Whether an opening AMOLED contour transition hides or clips the destination control at host-local [position]
 * at [time]. The fixed header stays responsive immediately, while hidden or clipped destination body hit targets
 * are gated by the same visibility and contour clipping used to draw them.
 */
@Suppress("ReturnCount")
internal fun SettingsPageMorph.blocksOpeningPointer(
    position: Offset,
    host: Rect,
    time: Float,
): Boolean {
    val openingInFlight = active && opening && time < 1f
    if (!openingInFlight || host.isEmpty) return false
    val native = nativeContours(host)
    val borderlessEntry = native?.isEmpty() == true && !hasLeavingFrame
    if (borderlessEntry || !isInBodyRegion(position, host)) return false
    val showNativeBody = incomingPresence(time) > 0f
    if (!showNativeBody || openingBodyAlpha(time, showNativeBody = true, borderlessEntry = false) <= 0f) return true
    val inNativeContour = native.orEmpty().any { it.containsHostLocal(position, host) }
    if (!inNativeContour) return !unoutlinedBodyIsVisible(time, borderlessEntry = false)
    return renderedContours(time).none { it.containsHostLocal(position, host) }
}

/** True when host-local [position] lies inside this contour's visible rectangle in [host]. */
private fun SettingsContour.containsHostLocal(
    position: Offset,
    host: Rect,
): Boolean =
    bounds
        .intersect(viewport)
        .intersect(host)
        .translate(-host.topLeft)
        .contains(position)

/** True when host-local [position] lies inside the measured page body rather than its fixed header. */
private fun SettingsPageMorph.isInBodyRegion(
    position: Offset,
    host: Rect,
): Boolean =
    when {
        viewports.isEmpty() && destinations.isEmpty() ->
            position.y >= ((leavingBodyTop ?: bodyTop) - host.top).coerceAtLeast(0f)
        viewports.values.any { it.intersect(host).translate(-host.topLeft).contains(position) } -> true
        else ->
            destinations.values.any { endpoint ->
                val visible = endpoint.bounds.intersect(viewports[endpoint.viewportToken] ?: host).intersect(host)
                visible.translate(-host.topLeft).contains(position)
            }
    }
