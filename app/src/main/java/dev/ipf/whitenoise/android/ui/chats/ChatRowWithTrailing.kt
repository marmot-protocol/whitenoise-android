package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults

/** The side inset [ChatRow] adds around its own surface. */
private val ChatRowInset = 8.dp

/**
 * A [ChatRow] with [trailing] content on the same surface, for lists of chats that add an action or a figure at the
 * end of each row (Groups in common, Manage storage). [chatRow] draws the chat with the modifier it is given. The
 * surface takes [shape] and [containerColor], and the chat row draws on [containerColor] too, so a row inside a card
 * keeps the card's fill. [stacked] moves [trailing] under the chat, at the end edge, so large text keeps the title
 * readable.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ChatRowWithTrailing(
    modifier: Modifier = Modifier,
    shape: Shape = WhiteNoiseListItemDefaults.shapes().shape,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    stacked: Boolean = false,
    trailing: @Composable () -> Unit,
    chatRow: @Composable (Modifier) -> Unit,
) {
    val surface = modifier.fillMaxWidth().clip(shape).background(containerColor)
    if (stacked) {
        Column(surface, horizontalAlignment = Alignment.End) {
            ChatRowOnSurface(containerColor, chatRow, Modifier.fillMaxWidth().withoutChatRowInset())
            trailing()
        }
    } else {
        Row(surface, verticalAlignment = Alignment.CenterVertically) {
            ChatRowOnSurface(containerColor, chatRow, Modifier.weight(1f).withoutChatRowInset())
            trailing()
        }
    }
}

/** Draws [chatRow] with [modifier] on [containerColor], which replaces the theme's surface when they differ. */
@Composable
@Suppress("FunctionNaming")
private fun ChatRowOnSurface(
    containerColor: Color,
    chatRow: @Composable (Modifier) -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    if (scheme.surface == containerColor) {
        chatRow(modifier)
    } else {
        MaterialTheme(colorScheme = scheme.copy(surface = containerColor)) { chatRow(modifier) }
    }
}

/** Cancels [ChatRow]'s own side inset, which the enclosing shared surface already provides. */
private fun Modifier.withoutChatRowInset(): Modifier =
    layout { measurable, constraints ->
        val inset = ChatRowInset.roundToPx()
        val sides = 2 * inset
        val placeable = measurable.measure(constraints.copy(constraints.minWidth + sides, constraints.maxWidth + sides))
        layout(placeable.width - sides, placeable.height) { placeable.place(-inset, 0) }
    }
