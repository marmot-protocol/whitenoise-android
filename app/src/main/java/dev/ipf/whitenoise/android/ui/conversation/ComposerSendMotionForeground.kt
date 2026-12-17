package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText

private const val TEXT_CONTRAST_OFFSET = 0.05f

/** Keep ink readable while the surface changes tone; interpolating opposite inks crosses zero contrast. */
internal fun composerMotionForeground(
    source: Color,
    destination: Color,
    fill: Color,
): Color {
    val backgroundLuminance = fill.luminance()

    /** WCAG contrast ratio of [foreground], composited over the fill, against that fill. */
    fun contrast(foreground: Color): Float {
        val inkLuminance = foreground.compositeOver(fill).luminance()
        return (maxOf(inkLuminance, backgroundLuminance) + TEXT_CONTRAST_OFFSET) /
            (minOf(inkLuminance, backgroundLuminance) + TEXT_CONTRAST_OFFSET)
    }
    return if (contrast(source) >= contrast(destination)) source else destination
}

/** True when [source] and [target] break text onto identical lines, so no reflow crossfade is needed. */
internal fun hasMatchingLineBreaks(
    source: TextLayoutResult,
    target: TextLayoutResult,
): Boolean =
    source.lineCount == target.lineCount &&
        (0 until source.lineCount).all { line ->
            source.getLineStart(line) == target.getLineStart(line) &&
                source.getLineEnd(line, visibleEnd = true) == target.getLineEnd(line, visibleEnd = true)
        }

/**
 * Draws the in-flight text, skipping dual-layer SrcOver crossfade when line breaks did not change so text
 * never dims to 75% opacity mid-flight.
 */
@Suppress("LongParameterList")
internal fun DrawScope.drawFlightTextLayouts(
    source: TextLayoutResult,
    target: TextLayoutResult,
    sourceOrigin: Offset,
    targetOrigin: Offset,
    color: Color,
    blend: Float,
) {
    if (hasMatchingLineBreaks(source, target)) {
        drawText(target, color = color, topLeft = targetOrigin)
    } else {
        if (blend < 1f) drawText(source, color = color, topLeft = sourceOrigin, alpha = 1f - blend)
        if (blend > 0f) drawText(target, color = color, topLeft = targetOrigin, alpha = blend)
    }
}
