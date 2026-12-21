package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.boundingRect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import dev.ipf.whitenoise.android.ui.common.SURFACE_MORPH_OUTLINE_HANDOVER_START
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphGeometry
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphResume
import dev.ipf.whitenoise.android.ui.common.surfaceArrivalPageAlpha
import dev.ipf.whitenoise.android.ui.common.surfaceMorphCardAlpha
import dev.ipf.whitenoise.android.ui.common.surfaceMorphInk
import dev.ipf.whitenoise.android.ui.common.surfaceMorphShape
import dev.ipf.whitenoise.android.ui.common.visibleIn

/** Hides clipped transition controls from TalkBack and non-Back keyboard events without blocking touch. */
@Composable
internal fun Modifier.settingsTransitionAccessibilityGate(
    key1: Any?,
    key2: Any? = null,
    key3: Any? = null,
    key4: Any? = null,
    blocked: () -> Boolean,
): Modifier {
    val active by remember(key1, key2, key3, key4) { derivedStateOf(blocked) }
    if (!active) return this
    return clearAndSetSemantics { hideFromAccessibility() }
        .onPreviewKeyEvent { it.key != Key.Back && it.key != Key.Escape }
}

/**
 * Consumes pointer events starting on or hitting regions whose drawn opacity is still zero, keeping
 * any press that began on a hidden point consumed through release while letting visible regions
 * accept taps immediately.
 */
@Composable
internal fun Modifier.settingsHiddenRegionPointerGate(isHiddenAt: (Offset) -> Boolean): Modifier {
    val currentHiddenAt = rememberUpdatedState(isHiddenAt)
    return settingsHiddenRegionPointerGate(Unit) { currentHiddenAt.value(it) }
}

/** Non-composable overload for hosts whose [isHiddenAt] callback closes only over [key]. */
internal fun Modifier.settingsHiddenRegionPointerGate(
    key: Any,
    isHiddenAt: (Offset) -> Boolean,
): Modifier =
    pointerInput(key) {
        val blockedPointers = mutableSetOf<PointerId>()
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                for (change in event.changes) {
                    val hidden = isHiddenAt(change.position)
                    if (change.pressed && !change.previousPressed) {
                        if (hidden) blockedPointers += change.id else blockedPointers.remove(change.id)
                    }
                    if (change.id in blockedPointers || hidden) {
                        change.consume()
                    }
                    if (!change.pressed) {
                        blockedPointers.remove(change.id)
                    }
                }
            }
        }
    }

/**
 * Returns whether [position] in host coordinates lands on a region that
 * [dev.ipf.whitenoise.android.ui.common.drawSurfaceArrival] does not yet paint or currently covers
 * with the moving bubble at [presence] and [ink].
 */
internal fun surfaceArrivalPointIsHidden(
    position: Offset,
    landing: SurfaceMorphGeometry?,
    presence: Float,
    ink: Float,
): Boolean {
    val p = presence.coerceIn(0f, 1f)
    val movingOutline = landing?.let { surfaceMorphShape(it, p) }
    val card = landing?.card?.visibleBounds
    return when {
        landing != null && card != null && card.contains(position) ->
            surfaceMorphCardAlpha(p) * ink <= 0f || movingOutline?.containsUniformRoundRectPoint(position) != true
        landing != null &&
            bubbleCoversUnderlay(landing, p) &&
            movingOutline?.containsUniformRoundRectPoint(position) == true -> true
        else -> surfaceArrivalPageAlpha(landing, p) * ink <= 0f
    }
}

/** Returns whether the moving bubble still paints fill over sibling page content at [presence]. */
private fun bubbleCoversUnderlay(
    landing: SurfaceMorphGeometry,
    presence: Float,
): Boolean {
    if (landing.card.outline.isSpecified) return true
    val span = 1f - SURFACE_MORPH_OUTLINE_HANDOVER_START
    val handover = ((presence - SURFACE_MORPH_OUTLINE_HANDOVER_START) / span).coerceIn(0f, 1f)
    return handover < 1f
}

/** Exact hit test against a uniform-radius [RoundRect] without allocating a Path. */
internal fun RoundRect.containsUniformRoundRectPoint(point: Offset): Boolean {
    if (!boundingRect.contains(point)) return false
    val rx = topLeftCornerRadius.x
    val ry = topLeftCornerRadius.y
    if (rx <= 0f || ry <= 0f) return true
    val dx = maxOf(0f, maxOf((left + rx) - point.x, point.x - (right - rx))) / rx
    val dy = maxOf(0f, maxOf((top + ry) - point.y, point.y - (bottom - ry))) / ry
    return dx * dx + dy * dy <= 1f
}

/** Exact hit test against [this] rectangle clipped by the corner radii of [corners] without allocating a Path. */
internal fun Rect.containsRoundRectPoint(
    point: Offset,
    corners: RoundRect,
): Boolean {
    if (!contains(point)) return false
    val radius =
        when {
            point.x < left + corners.topLeftCornerRadius.x && point.y < top + corners.topLeftCornerRadius.y ->
                Triple(
                    left + corners.topLeftCornerRadius.x,
                    top + corners.topLeftCornerRadius.y,
                    corners.topLeftCornerRadius,
                )
            point.x > right - corners.topRightCornerRadius.x && point.y < top + corners.topRightCornerRadius.y ->
                Triple(
                    right - corners.topRightCornerRadius.x,
                    top + corners.topRightCornerRadius.y,
                    corners.topRightCornerRadius,
                )
            point.x < left + corners.bottomLeftCornerRadius.x && point.y > bottom - corners.bottomLeftCornerRadius.y ->
                Triple(
                    left + corners.bottomLeftCornerRadius.x,
                    bottom - corners.bottomLeftCornerRadius.y,
                    corners.bottomLeftCornerRadius,
                )
            point.x > right - corners.bottomRightCornerRadius.x &&
                point.y > bottom - corners.bottomRightCornerRadius.y ->
                Triple(
                    right - corners.bottomRightCornerRadius.x,
                    bottom - corners.bottomRightCornerRadius.y,
                    corners.bottomRightCornerRadius,
                )
            else -> return true
        }
    val (cx, cy, corner) = radius
    if (corner.x <= 0f || corner.y <= 0f) return true
    val dx = (point.x - cx) / corner.x
    val dy = (point.y - cy) / corner.y
    return dx * dx + dy * dy <= 1f
}

/**
 * Gates pointer events during a top-level Settings bubble open using the exact visibility drawn by
 * [dev.ipf.whitenoise.android.ui.common.drawSurfaceArrival].
 */
@Composable
@Suppress("LongParameterList")
internal fun Modifier.settingsBubbleArrivalPointerGate(
    opening: Boolean,
    motion: Boolean,
    progress: () -> Float,
    landing: () -> SurfaceMorphGeometry?,
    resume: SurfaceMorphResume?,
): Modifier =
    settingsHiddenRegionPointerGate { position ->
        val current = progress()
        if (!opening || !motion || current >= 1f) {
            false
        } else {
            val presence = current.coerceIn(0f, 1f)
            val ink = surfaceMorphInk(presence, opening = true, resume)
            surfaceArrivalPointIsHidden(position, landing(), presence, ink)
        }
    }

/**
 * Returns whether [position] in host coordinates lands on a region hidden by
 * [settingsBorderlessRouteMotion] at [progress].
 */
@Suppress("LongParameterList")
internal fun settingsBorderlessPointIsHidden(
    position: Offset,
    progress: Float,
    origin: Rect?,
    bodyTop: Float,
    hostWidth: Float,
    hostHeight: Float,
    resume: SettingsContainerResume,
    originCornerRadiusPx: Float = 0f,
): Boolean {
    val p = progress.coerceIn(0f, 1f)
    if (p >= 1f || origin == null) return false
    val top = bodyTop.coerceIn(0f, hostHeight)
    if (position.y < top) return false
    if (resume.shrinking) return true
    val bodyAlpha = settingsResumedBodyAlpha(settingsContainerBodyAlpha(p), p, resume.resumedFrom)
    if (bodyAlpha <= 0f) return true
    val containerBounds = lerp(origin, Rect(0f, top, hostWidth, hostHeight), p)
    val startRadius = minOf(originCornerRadiusPx, minOf(origin.width, origin.height) / 2f)
    val radius = (startRadius * (1f - p)).coerceAtMost(minOf(containerBounds.width, containerBounds.height) / 2f)
    return !RoundRect(containerBounds, CornerRadius(radius)).containsUniformRoundRectPoint(position)
}

/**
 * Gates pointer events on a borderless Settings container entry or shrink reversal, keeping the
 * visible header interactive while blocking undrawn or covered body points.
 */
@Composable
internal fun Modifier.settingsBorderlessPointerGate(
    morph: SettingsCardMorph,
    origin: Rect?,
    progress: () -> Float,
    resume: SettingsContainerResume,
): Modifier {
    val originCornerRadiusPx = with(LocalDensity.current) { SettingsRowContainerCornerRadius.toPx() }
    return settingsHiddenRegionPointerGate { position ->
        val page = morph.page
        if (page == null || origin == null) {
            false
        } else {
            val host = morph.hostBounds
            settingsBorderlessPointIsHidden(
                position = position,
                progress = progress(),
                origin = origin.takeIf { it.visibleIn(host) }?.translate(-host.topLeft),
                bodyTop = page.bodyTop - host.top,
                hostWidth = host.width,
                hostHeight = host.height,
                resume = resume,
                originCornerRadiusPx = originCornerRadiusPx,
            )
        }
    }
}
