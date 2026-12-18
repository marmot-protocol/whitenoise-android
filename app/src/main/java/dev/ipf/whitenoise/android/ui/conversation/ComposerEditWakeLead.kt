package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize

/** Bounded vertical travel during a cold keyboard wake so the bubble starts gliding immediately. */
internal val EditWakeTravel = 16.dp

/** Freezes the active cold-wake offset so the main flight continues seamlessly from the last drawn frame. */
internal fun EditFlightImeState.latchWakeOffset() {
    latchedWakeOffsetPx = lastWakeOffsetPx
}

/**
 * Translates the source bubble and its text together by the active cold-keyboard wake offset while
 * preserving width, height, and color until the destination is known. Clamps against any live
 * rising keyboard edge so the bubble never dips behind the IME.
 */
internal fun EditFlightImeState.editWakeSource(
    source: ComposerEditSource,
    handoff: Float,
    metrics: EditImeMetrics,
    recordDraw: Boolean = false,
): ComposerEditSource {
    val offset = editWakeOffsetPx(source.frameBoundsOnScreen, handoff, metrics, recordDraw)
    return if (offset == 0f) {
        source
    } else {
        source.copy(
            frameBoundsOnScreen = source.frameBoundsOnScreen.translate(0f, offset),
            textBoundsOnScreen = source.textBoundsOnScreen.translate(0f, offset),
        )
    }
}

/**
 * Computes the vertical wake offset for [frame] at [handoff]. During an unheld cold-keyboard wait
 * ([EditFlightImeState.landingStartProgress] == null), eases smoothly across the wake window; once
 * the destination is known, returns the latched offset so the main flight continues without a jump.
 * Only updates [EditFlightImeState.lastWakeOffsetPx] when [recordDraw] is true.
 */
internal fun EditFlightImeState.editWakeOffsetPx(
    frame: Rect,
    handoff: Float,
    metrics: EditImeMetrics,
    recordDraw: Boolean = false,
): Float =
    when {
        !imeCoupled || wakeTravelPx <= 0f -> 0f
        landingStartProgress != null -> latchedWakeOffsetPx
        handoff <= 0f -> 0f
        else -> {
            val canvas = canvasCoordinates?.screenBounds()
            val minOffset = if (canvas != null) canvas.top - frame.top else 0f
            val maxOffset = if (canvas != null) canvas.bottom - frame.bottom else 0f
            if (canvas == null || minOffset >= maxOffset) {
                0f
            } else {
                val fraction = (handoff / EDIT_COLD_LEAD_END).coerceIn(0f, 1f)
                val direction = if (frame.bottom <= canvas.top + canvas.height * 0.5f) 1f else -1f
                val raw = (direction * wakeTravelPx * fraction).coerceIn(minOffset, maxOffset)
                val offset =
                    if (metrics.usesImeProjection && metrics.imeBottomPx > metrics.navBottomPx) {
                        minOf(raw, canvas.bottom - metrics.imeBottomPx - frame.bottom).coerceAtLeast(minOffset)
                    } else {
                        raw
                    }
                if (recordDraw) lastWakeOffsetPx = offset
                offset
            }
        }
    }

/** Fit the visible layout uniformly about its leading edge until it has room at full size. */
internal fun editLineScale(
    space: Float,
    extent: Float,
): Float = if (extent > 0f) (space / extent).coerceIn(0f, 1f) else 1f

/** Paragraph direction of the first line, defaulting to LTR for empty layouts. */
internal fun resolveEditParagraphDirection(layout: TextLayoutResult): ResolvedTextDirection =
    if (layout.lineCount == 0) ResolvedTextDirection.Ltr else layout.getParagraphDirection(0)

/** Screen origin of these coordinates, falling back to window bounds when the screen position is not finite. */
internal fun LayoutCoordinates.canvasScreenOrigin(): Offset? =
    takeIf { it.isAttached }?.let { coords ->
        val screen = coords.positionOnScreen()
        if (screen.x.isFinite() && screen.y.isFinite()) screen else coords.boundsInWindow().topLeft
    }

/** Screen bounds of attached, non-empty coordinates; null otherwise. */
internal fun LayoutCoordinates.screenBounds(): Rect? =
    takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 }?.let { coords ->
        val origin = coords.canvasScreenOrigin()
        origin?.let { Rect(it, coords.size.toSize()) }
    }
