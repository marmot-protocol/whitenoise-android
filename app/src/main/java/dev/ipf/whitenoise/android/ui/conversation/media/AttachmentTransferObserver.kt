package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.navigation.RememberAbandonmentGuard
import kotlinx.coroutines.flow.StateFlow

/**
 * Acquires a transfer-state observer synchronously for first-frame reads while releasing on both
 * abandoned compositions ([RememberAbandonmentGuard]) and committed disposal ([DisposableEffect]).
 */
@Composable
internal fun rememberAttachmentTransferStateFlow(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    initiallyAvailable: Boolean,
): StateFlow<AttachmentTransferState> {
    val key = "$messageIdHex#$attachmentIndex"
    val guard =
        remember(controller, key, initiallyAvailable) {
            RememberAbandonmentGuard(
                controller.attachmentTransferState(
                    messageIdHex = messageIdHex,
                    attachmentIndex = attachmentIndex,
                    initiallyAvailable = initiallyAvailable,
                ),
            ) { controller.releaseAttachmentTransferState(messageIdHex, attachmentIndex) }
        }
    DisposableEffect(guard) {
        onDispose { controller.releaseAttachmentTransferState(messageIdHex, attachmentIndex) }
    }
    return guard.value
}
