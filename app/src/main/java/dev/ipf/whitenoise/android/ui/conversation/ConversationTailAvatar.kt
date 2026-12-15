package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/** Applied to the existing sender avatar and its badge together, across message and agent rows. */
internal val LocalTailAvatarMotion = compositionLocalOf<Modifier> { Modifier }

/** Only the newest row continuing a sender run inherits a stationary avatar from its older neighbour. */
@Composable
@Suppress("FunctionNaming")
internal fun TimelineBubbleColumn(
    modifier: Modifier,
    itemId: String,
    avatarEntrance: ConversationTailEntrance?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val avatarMotion =
        remember(avatarEntrance, itemId) {
            if (avatarEntrance == null) {
                Modifier
            } else {
                Modifier.graphicsLayer {
                    translationY = avatarEntrance.senderAvatarTranslationY(itemId)
                }
            }
        }
    CompositionLocalProvider(LocalTailAvatarMotion provides avatarMotion) {
        Column(modifier, content = content)
    }
}
