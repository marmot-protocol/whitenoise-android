package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.text.style.TextOverflow

/**
 * How a file [name] that is too long for its line is shortened: in the middle, which keeps its extension. Compose clips
 * the part it keeps at the far end of a right-to-left name, so such a name is shortened at its end instead.
 */
internal fun fileNameOverflow(name: String): TextOverflow {
    val rightToLeft = name.startsRightToLeft()
    return if (rightToLeft) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis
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
