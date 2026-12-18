package dev.ipf.whitenoise.android.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

private const val MAX_GRAY = 255
private const val LIGHT_ON_DARK_GRAY = 153
private const val DARK_ON_LIGHT_GRAY = 102
private const val LUMINANCE_OFFSET = 0.05f
private const val MINIMUM_CONTRAST = 4.5f

/** Each gray's relative luminance, computed once: every bubble footer searches these grays as it composes. */
private val labelGrayLuminance = FloatArray(MAX_GRAY + 1) { Color(it, it, it).luminance() }

/** Prefer a quiet gray for footer labels, moving only as far as needed to keep small text readable. */
internal fun messageFooterLabelColor(
    container: Color,
    content: Color,
): Color {
    val background = container.luminance()
    val preferred = if (content.luminance() > background) LIGHT_ON_DARK_GRAY else DARK_ON_LIGHT_GRAY
    // The nearest readable gray, taking the darker one when two are equally near.
    for (distance in 0..MAX_GRAY) {
        val darker = preferred - distance
        if (darker >= 0 && readable(background, darker)) return Color(darker, darker, darker)
        val lighter = preferred + distance
        if (lighter <= MAX_GRAY && readable(background, lighter)) return Color(lighter, lighter, lighter)
    }
    throw NoSuchElementException("No gray reaches $MINIMUM_CONTRAST:1 against the footer background")
}

/** Whether [gray] reaches the minimum contrast ratio against a [background] of that relative luminance. */
private fun readable(
    background: Float,
    gray: Int,
): Boolean {
    val foreground = labelGrayLuminance[gray]
    return (maxOf(background, foreground) + LUMINANCE_OFFSET) / (minOf(background, foreground) + LUMINANCE_OFFSET) >=
        MINIMUM_CONTRAST
}
