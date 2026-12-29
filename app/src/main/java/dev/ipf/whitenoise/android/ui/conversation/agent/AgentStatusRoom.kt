package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/**
 * Makes words that show the line [current] as tall as they would be with the tallest of the [possible] lines, at their
 * own width and font size. A status that changes then moves no button above or below it. The other lines are only
 * measured, so TalkBack never finds them.
 */
@Composable
internal fun Modifier.roomForLines(
    current: String?,
    possible: List<String>,
    style: TextStyle,
    maxLines: Int = Int.MAX_VALUE,
): Modifier {
    val measurer = rememberTextMeasurer(cacheSize = possible.size + 1)
    return layout { measurable, constraints ->
        val width = Constraints(maxWidth = constraints.maxWidth)
        val heightOf = { line: String ->
            measurer
                .measure(line, style, TextOverflow.Ellipsis, maxLines = maxLines, constraints = width)
                .size.height
        }
        val missing = (possible.maxOfOrNull(heightOf) ?: 0) - (current?.let(heightOf) ?: 0)
        val wanted = measurable.minIntrinsicHeight(constraints.maxWidth) + missing.coerceAtLeast(0)
        val minHeight = wanted.coerceIn(constraints.minHeight, constraints.maxHeight)
        val placeable = measurable.measure(constraints.copy(minHeight = minHeight))
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }
}

/**
 * Keeps a row's words, or a whole row, exactly as tall as when the menu opened; [owner] is the agent or setting it
 * shows. The menu grows upwards, so a taller row would move every button above it. [roomForLines] has made room for
 * what an agent can do meanwhile; a longer name or model that arrives later is cut off until the next opening.
 */
@Composable
internal fun Modifier.keepingOpeningHeight(owner: String): Modifier {
    val density = LocalDensity.current
    val opening = remember(owner, density) { mutableIntStateOf(0) }
    return onSizeChanged { if (opening.intValue == 0) opening.intValue = it.height }
        .then(if (opening.intValue == 0) Modifier else Modifier.height(with(density) { opening.intValue.toDp() }))
}

/**
 * Keeps the words of the agent [pubkeyHex] at least as tall as they have been while the page is open, for lines that
 * [roomForLines] cannot know, such as a name or a model that got shorter.
 */
@Composable
internal fun Modifier.keepingTallest(pubkeyHex: String): Modifier {
    val density = LocalDensity.current
    val tallest = remember(pubkeyHex, density) { mutableIntStateOf(0) }
    return onSizeChanged { tallest.intValue = maxOf(tallest.intValue, it.height) }
        .heightIn(min = with(density) { tallest.intValue.toDp() })
}
