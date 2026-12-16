package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R

internal const val COMPOSER_EDIT_CANCEL_TAG = "conversation.composer.edit.cancel"
internal const val COMPOSER_EDIT_PENCIL_TAG = "conversation.composer.edit.pencil"
private val PencilSize = 16.dp

/** The pill announces edit mode even when the pencil is hidden. Cancel remains a separate action on narrow screens. */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerEditPill(
    onCancelEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val editMode = stringResource(R.string.edit_message)
    Box(
        modifier.size(width = 66.dp, height = ComposerActionRowHeight).semantics { contentDescription = editMode },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f), CircleShape)
                .padding(start = 6.dp, end = 36.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Icon(
                painterResource(R.drawable.ic_edit),
                contentDescription = null,
                modifier = Modifier.testTag(COMPOSER_EDIT_PENCIL_TAG).wholeOrNothing(PencilSize).size(PencilSize),
                tint = color,
            )
        }
        val description = stringResource(R.string.cancel_edit)
        // Anchor a real target against Send. On narrow rows the extra touch area extends toward the pencil.
        Box(
            modifier =
                Modifier
                    .align(Alignment.CenterEnd)
                    .wrapContentWidth(Alignment.End, unbounded = true)
                    .size(ComposerActionRowHeight)
                    .clickable(role = Role.Button, onClick = onCancelEdit)
                    .semantics { contentDescription = description }
                    .testTag(COMPOSER_EDIT_CANCEL_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = color,
            )
        }
    }
}

/** Lays out nothing when less than [size] is available, so a squeezed icon never draws as a sliver. */
private fun Modifier.wholeOrNothing(size: Dp): Modifier =
    layout { measurable, constraints ->
        if (constraints.maxWidth < size.roundToPx()) {
            layout(0, 0) {}
        } else {
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
    }
