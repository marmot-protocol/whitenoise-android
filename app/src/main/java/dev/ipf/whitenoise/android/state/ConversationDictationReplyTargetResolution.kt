package dev.ipf.whitenoise.android.state

/** One atomic view of the mounted reply composer for an immutable dictation origin. */
internal sealed interface ConversationDictationReplyTargetResolution {
    val available: Boolean?

    data object Detached : ConversationDictationReplyTargetResolution {
        override val available: Boolean? = null
    }

    data object Mismatch : ConversationDictationReplyTargetResolution {
        override val available: Boolean = false
    }

    data class Mounted(
        val controller: ConversationController,
        override val available: Boolean,
    ) : ConversationDictationReplyTargetResolution
}

/** The newest controller owns a transient double-mount; a mismatch fails closed instead of using an older composer. */
internal fun resolveConversationDictationReplyTarget(
    controllers: Iterable<ConversationController>,
    accountRef: String,
    groupIdHex: String,
    replyToMessageIdHex: String?,
): ConversationDictationReplyTargetResolution {
    val controller =
        newestMatchingController(controllers) { controller ->
            controller.matchesConversation(accountRef, groupIdHex)
        } ?: return ConversationDictationReplyTargetResolution.Detached
    return if (
        controller.editingMessageId == null &&
        controller.replyingTo
            ?.messageIdHex
            .equals(replyToMessageIdHex, ignoreCase = true)
    ) {
        ConversationDictationReplyTargetResolution.Mounted(
            controller,
            available = !controller.lostReplyTarget(replyToMessageIdHex),
        )
    } else {
        ConversationDictationReplyTargetResolution.Mismatch
    }
}

/**
 * Whether the chat knows that the replied-to message was deleted. A reply chosen while the message was still being sent
 * names it by its send token, so the event ID that a send would publish is asked about too, also when a send
 * took it and its row is gone since. A message outside the loaded window is unknown, which does not count as deleted.
 */
internal fun ConversationController.lostReplyTarget(messageId: String?): Boolean =
    messageId != null &&
        setOfNotNull(messageId, confirmedReplyTarget(messageId), window.sentReplyIds[messageId])
            .any(::isMessageKnownGone)
