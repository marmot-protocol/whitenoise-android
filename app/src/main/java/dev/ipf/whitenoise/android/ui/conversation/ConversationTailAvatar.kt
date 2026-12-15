package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.layout
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleBottomAlignmentLine

/** Applied to the existing sender avatar and its badge together, across message and agent rows. */
internal val LocalTailAvatarMotion = compositionLocalOf<Modifier> { Modifier }

/** Measure every newest bubble, including a sender's first. Only a continuing run inherits its predecessor's avatar. */
@Composable
@Suppress("FunctionNaming")
internal fun TimelineBubbleColumn(
    modifier: Modifier,
    itemId: String,
    avatarEntrance: ConversationTailEntrance?,
    continuesRun: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val avatarMotion =
        remember(avatarEntrance, itemId, continuesRun) {
            if (avatarEntrance == null || !continuesRun) {
                Modifier
            } else {
                Modifier.graphicsLayer {
                    translationY = avatarEntrance.senderAvatarTranslationY(itemId)
                }
            }
        }
    CompositionLocalProvider(LocalTailAvatarMotion provides avatarMotion) {
        Column(modifier.measureTailAvatar(avatarEntrance, itemId, continuesRun), content = content)
    }
}

/** Read the same bubble edge as the avatar slot, including partially expanded or wrapped reaction rows. */
private fun Modifier.measureTailAvatar(
    entrance: ConversationTailEntrance?,
    itemId: String,
    continuesRun: Boolean,
): Modifier {
    if (entrance == null) return this
    return layout { measurable, constraints ->
        val bubble = measurable.measure(constraints)
        val bottom = bubble[MessageBubbleBottomAlignmentLine]
        val inset = if (bottom == AlignmentLine.Unspecified) 0 else (bubble.height - bottom).coerceAtLeast(0)
        entrance.onTailAvatarMeasured(itemId, continuesRun, inset)
        layout(bubble.width, bubble.height) { bubble.placeRelative(0, 0) }
    }
}
