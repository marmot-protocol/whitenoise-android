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
        val sameReply = delivery.target.replyToMessageIdHex.equals(replyToMessageIdHex, ignoreCase = true)
        val changed = editingMessageId != null || !sameReply
        if (changed && !delivery.completion.dispatch.holdsDraft) delivery.replyInvalidated = true
    }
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
 * Whether a recording or a send beside the slot waits to take the free slot. While a recorder is still closing nothing
 * takes it, so this is what waited for that recorder.
 */
private val ConversationDictationController.nextInSlotWaits: Boolean
    get() =
        state is ConversationDictationState.Idle &&
            (followUp.queue.isNotEmpty() || asideDeliveries.all.isNotEmpty())

/**
 * Keeps the foreground service of the recorder of [captureGeneration], which has just closed, for the dictation that
 * waited to take the slot, instead of stopping it and asking for it again, which Android can refuse once the app is in
 * the background. The service narrows itself to the type the next dictation needs. False when none waits.
 */
internal fun ConversationDictationController.keepLeaseForNextInSlot(captureGeneration: Long): Boolean =
    nextInSlotWaits && foregroundLease.handOverAfterCaptureClosed(captureGeneration)

/**
 * Lets the recording or send that waited for a closing recorder take the slot once it is closed. If none of them can
 * take it after all, the service that was kept for them ends.
 */
internal fun ConversationDictationController.takeSlotAfterCaptureClosed() {
    if (state !is ConversationDictationState.Idle || foregroundLease.releaseDeferred) return
    promoteFollowUp(previousDelivered = true)
    if (state is ConversationDictationState.Idle && foregroundLease.handedOver) releaseDurableSessionLease()
}
