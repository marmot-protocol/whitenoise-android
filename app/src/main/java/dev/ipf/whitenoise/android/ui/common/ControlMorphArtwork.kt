package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp

/**
 * The morph's hairline edge for outer [bounds] with corner [radius]. Material's border is wholly
 * inside the measured outer edge; matching its centerline and radius means handing chrome back
 * cannot shift half a stroke.
 */
internal fun DrawScope.drawControlMorphOutline(
    bounds: Rect,
    radius: Float,
    color: Color,
    width: Float,
    alpha: Float = 1f,
) {
    val stroke = width.coerceAtMost(minOf(bounds.width, bounds.height))
    val inset = stroke / 2f
    val strokeBounds = bounds.deflate(inset)
    drawRoundRect(
        color,
        strokeBounds.topLeft,
        strokeBounds.size,
        CornerRadius((radius - inset).coerceAtLeast(0f)),
        alpha = alpha,
        style = Stroke(stroke),
    )
}

/** The same native-size pen decoration sits at the center of each moving outline. */
internal fun DrawScope.drawControlMorphPen(
    bounds: Rect,
    painter: Painter,
    tint: Color,
    alpha: Float,
) {
    if (alpha <= 0f) return
    val iconSize = 24.dp.toPx()
    translate(bounds.center.x - iconSize / 2f, bounds.center.y - iconSize / 2f) {
        with(painter) { draw(Size(iconSize, iconSize), alpha = alpha, colorFilter = ColorFilter.tint(tint)) }
    }
}

private const val MORPH_DECORATION_EXIT_END = 0.80f
private const val MORPH_DECORATION_ENTER_START = 0.05f
private const val MORPH_DECORATION_ENTER_SPAN = 0.65f
private const val MORPH_CONTENT_ENTER_START = 0.50f
private const val MORPH_CONTENT_ENTER_SPAN = 0.42f
private const val MORPH_CONTENT_EXIT_END = 0.22f

/** Outgoing decoration fades before destination content enters; incoming decoration follows content exit. */
internal fun morphDecorationAlpha(
    origin: Float,
    target: Float,
    fraction: Float,
    separatePhases: Boolean,
): Float {
    val t =
        when {
            !separatePhases -> fraction
            target < origin -> (fraction / MORPH_DECORATION_EXIT_END).coerceIn(0f, 1f)
            else -> ((fraction - MORPH_DECORATION_ENTER_START) / MORPH_DECORATION_ENTER_SPAN).coerceIn(0f, 1f)
        }
    return origin + (target - origin) * t
}

/**
 * Keeps destination content hidden while the morphing container is compact, and clears it early on return.
 * A reversal that seeds partial content toward a higher target keeps fading it out through the compact
 * phase instead of holding it, so stale content never lingers over the pen before the reveal.
 */
internal fun morphContentAlpha(
    origin: Float,
    target: Float,
    fraction: Float,
    separatePhases: Boolean,
): Float {
    if (!separatePhases) return origin + (target - origin) * fraction
    if (target > origin) {
        val staleRemaining = origin * (1f - (fraction / MORPH_CONTENT_EXIT_END).coerceIn(0f, 1f))
        val enter = ((fraction - MORPH_CONTENT_ENTER_START) / MORPH_CONTENT_ENTER_SPAN).coerceIn(0f, 1f)
        return staleRemaining + target * enter
    }
    return origin + (target - origin) * (fraction / MORPH_CONTENT_EXIT_END).coerceIn(0f, 1f)
}
