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
    ) : ConversationDictationReplyTargetResolution {
        override val available: Boolean = true
    }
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
        ConversationDictationReplyTargetResolution.Mounted(controller)
    } else {
        ConversationDictationReplyTargetResolution.Mismatch
    }
}

/**
 * Whether the chat knows that the replied-to message was deleted. A message outside the loaded window is unknown, which
 * does not count as deleted. The chat keeps a removal known for as long as the reply to that message is open.
 */
internal fun ConversationController.lostReplyTarget(messageId: String?): Boolean =
    messageId != null && (isMessageDeleted(messageId) || messageId in pendingTimelineRemovedMessageIds)

/** Drops the rows that a page proves gone and names them to the screen, a dictated edit and a dictated reply. */
internal fun ConversationController.removeDepartedRows(ids: Set<String>) {
    if (ids.isEmpty()) return
    pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds + ids
    ids.forEach(::removeProjectedRecord)
}
