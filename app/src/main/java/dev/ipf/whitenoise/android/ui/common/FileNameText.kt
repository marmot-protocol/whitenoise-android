package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/** The longest extension, with its dot, that a shortened right-to-left name keeps. */
private const val LONGEST_EXTENSION = 9

/**
 * A file [name] on one line, laid out by its own direction. One that is too long is shortened in the middle, which
 * keeps its extension. Compose clips the part it keeps at the far end of a right-to-left name, so the extension of such
 * a name is laid out separately, after the shortened rest.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FileNameText(
    name: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val rightToLeft = name.startsRightToLeft()
    val dot = name.lastIndexOf('.')
    if (!rightToLeft || dot <= 0 || name.length - dot !in 2..LONGEST_EXTENSION) {
        val overflow = if (rightToLeft) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis
        Text(name, modifier, color, style = style, maxLines = 1, overflow = overflow)
        return
    }
    Layout(
        content = {
            for (part in listOf(name, name.substring(0, dot), name.substring(dot))) {
                val ownDirection = style.copy(textDirection = TextDirection.Rtl)
                Text(part, color = color, style = ownDirection, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        modifier = modifier.clearAndSetSemantics { text = AnnotatedString(name) },
        measurePolicy = rightToLeftName,
    )
}

/** Shows the whole name where it fits, otherwise the shortened name with the extension on its left. */
private val rightToLeftName =
    MeasurePolicy { (whole, start, extension), constraints ->
        if (whole.maxIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth) {
            val line = whole.measure(constraints)
            return@MeasurePolicy layout(line.width, line.height) { line.place(0, 0) }
        }
        val end = extension.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val rest = (constraints.maxWidth - end.width).coerceAtLeast(0)
        val line = start.measure(Constraints(minWidth = rest, maxWidth = rest, maxHeight = constraints.maxHeight))
        layout(constraints.maxWidth, maxOf(line.height, end.height, constraints.minHeight)) {
            // Letters of another script can come from a font with another height.
            val baseline = maxOf(line[FirstBaseline], end[FirstBaseline])
            end.place(0, baseline - end[FirstBaseline])
            line.place(end.width, baseline - line[FirstBaseline])
        }
    }

/** Whether the first letter with a direction reads right to left, as the paragraph laying out the name decides. */
private fun String.startsRightToLeft(): Boolean {
    val strong =
        codePoints()
            .map { Character.getDirectionality(it).toInt() }
            .filter { it in StrongDirections }
            .findFirst()
    return strong.isPresent && strong.asInt != Character.DIRECTIONALITY_LEFT_TO_RIGHT.toInt()
}

/** Bidirectional classes that set a paragraph's direction. */
private val StrongDirections =
    setOf(
        Character.DIRECTIONALITY_LEFT_TO_RIGHT.toInt(),
        Character.DIRECTIONALITY_RIGHT_TO_LEFT.toInt(),
        Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC.toInt(),
    )
