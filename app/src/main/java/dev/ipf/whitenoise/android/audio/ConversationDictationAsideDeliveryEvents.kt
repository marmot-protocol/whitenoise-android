package dev.ipf.whitenoise.android.audio

/**
 * The person lost a chat. Its sends beside the slot stop, and their words, which reached no draft, stay readable once
 * the slot shows them, as for a dictation that loses its chat in the slot.
 */
internal fun ConversationDictationController.stopAsideDeliveriesFor(
    accountRef: String,
    groupIdHex: String,
) {
    asideDeliveries.all.filter { it.target.matchesConversation(accountRef, groupIdHex) }.forEach { delivery ->
        delivery.targetRemoved = true
        val transcript = delivery.completion.transcript
        settleAsideDelivery(delivery.sessionId) {
            fail(
                delivery.sessionId,
                delivery.target,
                ConversationDictationFailure.Unknown,
                captureEnd = DictationFailureCapture.Cancel,
                retainedTranscript = transcript,
            )
        }
    }
}

/** An account that became unavailable ends its sends beside the slot, as it cancels its dictation in the slot. */
internal fun ConversationDictationController.dropAsideDeliveriesOf(accountRef: String) {
    asideDeliveries.all.filter { it.target.accountRef.equals(accountRef, ignoreCase = true) }.forEach { delivery ->
        delivery.completion.reset()
        asideDeliveries.remove(delivery)
    }
}

/**
 * A composer shows another reply or an open edit. As for the slot's own dictation, that stops a send of its chat beside
 * the slot until the send took its draft.
 */
internal fun ConversationDictationController.noteAsideReplyShown(
    accountRef: String,
    groupIdHex: String,
    replyToMessageIdHex: String?,
    editingMessageId: String?,
) {
    asideDeliveries.all.filter { it.target.matchesConversation(accountRef, groupIdHex) }.forEach { delivery ->
        val changed = !delivery.target.isShownBy(replyToMessageIdHex, editingMessageId)
        if (changed && !delivery.completion.dispatch.holdsDraft) delivery.replyInvalidated = true
    }
}

/** Whether a composer that shows this reply and this open edit is still the one that the target was captured from. */
internal fun ConversationDictationTarget.isShownBy(
    shownReplyId: String?,
    shownEditId: String?,
): Boolean =
    if (editingMessageId != null || shownEditId != null) {
        editingMessageId == shownEditId
    } else {
        replyToMessageIdHex.equals(shownReplyId, ignoreCase = true)
    }

/** A changed translation choice stops the sends of its chat beside the slot that translate. */
internal fun ConversationDictationController.noteAsideTranslationChanged(
    accountRef: String,
    groupIdHex: String,
) {
    asideDeliveries.all
        .filter { it.target.matchesConversation(accountRef, groupIdHex) && it.target.outgoingTranslation != null }
        .forEach { it.translationInvalidated = true }
}

/** A remounted composer whose translation choice differs from the one a send beside the slot captured stops it. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.syncAsideTranslationBinding(
    binding: ConversationDictationTranslationBinding?,
) {
    if (binding == null) return
    asideDeliveries.all.forEach { delivery ->
        val target = delivery.target
        val mismatched = binding.matches(target) && binding.resolve()?.choice != target.outgoingTranslation
        if (target.outgoingTranslation != null && mismatched) delivery.translationInvalidated = true
    }
}

/**
 * Ends a Send that cannot go out and keeps its words. In the session slot that happens at once. Beside the slot the
 * words reach the draft now, and the failure is shown once the send is back in the slot.
 */
internal fun ConversationDictationController.blockSend(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
) {
    val blocked = { fail(sessionId, target, ConversationDictationFailure.SendBlocked, retainedTranscript = transcript) }
    if (asideDeliveries.of(sessionId) == null) {
        blocked()
    } else {
        recoverRecognizedDraftResult(sessionId, target, transcript)
        settleAsideDelivery(sessionId, blocked)
    }
}

/**
 * A send that came back while the recorder before it was still closing runs under that recorder's foreground service.
 * When the recorder of [closedSessionId] is closed, the send keeps the service instead of the service being stopped
 * and asked for again, which Android can refuse once the app is in the background. The service then narrows itself to
 * the type a Send needs, because the microphone is no longer required. False when no such send has the slot.
 */
internal fun ConversationDictationController.keepLeaseForReturnedSend(
    closedSessionId: Long,
    captureGeneration: Long,
): Boolean =
    returnedSendInSlot &&
        state.sessionId != closedSessionId &&
        foregroundLease.handOverAfterCaptureClosed(captureGeneration)
