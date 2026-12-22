package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.nativeAttachmentSourceId
import kotlinx.coroutines.CancellationException

/** Returns the conversation's owning account or cancels outbound staging cleanly when unavailable. */
internal fun ConversationController.requireShareAccountRef(): String {
    val account = conversationAccountRef
    return account ?: cancelStagedShare("shared attachment account unavailable")
}

/** Captures the source alias before staging, including library rows that are outside the loaded timeline window. */
internal fun ConversationController.sharedAttachmentOwnership(messageIdHex: String): SharedMediaOwnership =
    SharedMediaOwnership(
        requireShareAccountRef(),
        group.groupIdHex,
        nativeAttachmentSourceId(messageIdHex) ?: messageIdHex,
    )

/** Cancels outbound staging when the owning attachment body is retired or under reconciliation. */
internal fun cancelStagedShare(reason: String): Nothing = throw CancellationException(reason)

/** Cancels share staging if [source] was removed or its account body fence retired. */
internal fun requireShareSourceCurrent(
    messageFence: Long,
    source: MessageShareAttachmentSource,
    bodyToken: AttachmentBodyFence.Token,
) {
    if (!AttachmentCachePublication.isMessageFenceCurrent(messageFence, source.messageIdHex, source.ciphertextSha256)) {
        throw CancellationException("shared message was removed")
    }
    if (!AttachmentBodyFence.isCurrent(bodyToken)) {
        cancelStagedShare("shared attachment was removed")
    }
}
