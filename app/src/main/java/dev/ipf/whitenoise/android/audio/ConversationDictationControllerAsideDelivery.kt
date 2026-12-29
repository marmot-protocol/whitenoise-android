@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

/** The completion state of one session, bound to this controller's access to drafts and open edits. */
internal fun ConversationDictationController.newCompletionOwner() =
    ConversationDictationCompletionOwner(
        readDraft = { readTargetDraft(it) },
        writeDraft = { target, revision, value -> writeTargetDraft(target, revision, value) },
        completionWrite = { target, revision, value -> completeTargetDraft(target, revision, value) },
    )

/** The completion state of [sessionId]: its own while its send is beside the slot, the slot's otherwise. */
internal fun ConversationDictationController.completionOf(sessionId: Long): ConversationDictationCompletionOwner =
    asideDeliveries.of(sessionId)?.completion ?: completion

/** Whether [sessionId] still has a delivery to finish, in the session slot or beside it. */
internal fun ConversationDictationController.ownsDelivery(sessionId: Long): Boolean =
    state.sessionId == sessionId || asideDeliveries.of(sessionId) != null

/** Whether the person lost the chat that the delivery of [sessionId] belongs to. */
internal fun ConversationDictationController.deliveryTargetRemoved(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.targetRemoved ?: draftTargetRemoved

/** Whether the reply captured by [sessionId] no longer matches its composer, so its Send fails closed. */
internal fun ConversationDictationController.replyInvalidatedFor(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.replyInvalidated ?: (originReplyInvalidatedSessionId == sessionId)

/** Whether the translation choice captured by [sessionId] was changed, so its Send fails closed. */
internal fun ConversationDictationController.translationInvalidatedFor(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.translationInvalidated ?: (originTranslationInvalidatedSessionId == sessionId)

/** Whether the foreground service only protects what the slot holds: a failure, or a send that came back to end. */
internal val ConversationDictationController.leaseOnlyProtects: Boolean
    get() {
        val current = state
        val returned = current.sessionId != null && current.sessionId == asideDeliveries.returnedSessionId
        return current is ConversationDictationState.Failed ||
            (returned && current is ConversationDictationState.Processing)
    }

/**
 * The recording that takes the session slot next: the oldest whose chat has no send beside the slot, because that
 * message has to arrive first. [busy] is the chat of a dictation that is about to step aside. None while the queue is
 * held.
 */
internal fun ConversationDictationController.nextFollowUp(
    busy: ConversationDictationKey? = null,
): ConversationDictationFollowUpOwner.Pending? = followUp.head { it.key == busy || asideDeliveries.holds(it.key) }

/**
 * Lets a dictation that only has its Send left make way for a recording that waits for another chat. The membership
 * check, the translation and the attachments of that Send can take long, and none of them needs the speech service.
 * The Send goes on beside the slot and comes back when the slot is free. A recording for the same chat keeps waiting,
 * so that the messages of one chat arrive in the order they were spoken.
 */
@Suppress("ReturnCount")
internal fun ConversationDictationController.stepAsideForWaitingRecording(): Boolean {
    val current = state as? ConversationDictationState.Processing ?: return false
    val sessionId = current.sessionId
    val target = current.target
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    // A recording that has not opened its recorder yet starts afresh instead, once the slot is free anyway.
    val waiting = nextFollowUp(busy = key)?.takeIf { it.phase != Phase.Arming } ?: return false
    if (!canStepAside(sessionId, target)) return false
    conversationDictationDiagnostic("event=follow_up action=stepped_aside for_session=${waiting.sessionId}")
    asideDeliveries.add(
        ConversationDictationAsideDelivery(
            sessionId = sessionId,
            target = target,
            completion = completion,
            replyInvalidated = originReplyInvalidatedSessionId == sessionId,
            translationInvalidated = originTranslationInvalidatedSessionId == sessionId,
        ),
    )
    // The send keeps its own completion state, so releasing the slot cannot cancel or reset it.
    completion = newCompletionOwner()
    clearRecognitionSession(cancel = false)
    resetTranscriptSession()
    state = ConversationDictationState.Idle
    promoteFollowUp(previousDelivered = true)
    return true
}

/**
 * Only a plain Send whose words are all recognized may leave the slot. Audio that still waits, a failure that is being
 * recovered, a saved recovery and a Send that must keep its text for review all need the slot's own handling.
 */
private fun ConversationDictationController.canStepAside(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val onlySends =
        finishRequested &&
            requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
            target.mode == ConversationDictationMode.InApp &&
            target.editingMessageId == null
    val nothingToTranscribe =
        generation.session == null &&
            !foregroundMicrophoneRequired &&
            retainedAudioFailure == null &&
            unresolvedRecognitionFailure == null &&
            !callerAudioHasPendingOr(true)
    val plainSend =
        !recoveryHandedToComposer &&
            !draftTargetRemoved &&
            !completion.draftRecovery.owns(sessionId, target) &&
            followUp.blockedSendSessionId != sessionId
    val underWay = completion.validation.validationInProgress(sessionId) || completion.dispatch.launched
    val roomBeside = !asideDeliveries.full && !foregroundLease.releaseDeferred
    return onlySends && nothingToTranscribe && plainSend && underWay && roomBeside
}

/**
 * Puts a send that waits beside the slot back into the free slot. One that is still on its way goes on there like any
 * other Send, with Paste and Cancel until its handover and under the foreground service again. One that ended without
 * delivering runs the step that says so, which leaves its words in the draft and shows the reason.
 */
internal fun ConversationDictationController.returnAsideDelivery() {
    if (state !is ConversationDictationState.Idle) return
    val delivery = asideDeliveries.takeNext() ?: return
    val resume = delivery.resume
    conversationDictationDiagnostic(
        "event=follow_up action=returned returned_session=${delivery.sessionId} ended=${resume != null}",
    )
    completion = delivery.completion
    draftTargetRemoved = delivery.targetRemoved
    if (delivery.replyInvalidated) originReplyInvalidatedSessionId = delivery.sessionId
    if (delivery.translationInvalidated) originTranslationInvalidatedSessionId = delivery.sessionId
    finishRequested = true
    foregroundMicrophoneRequired = false
    // A recording for this chat that still waits is judged by how this send ends.
    if (followUp.queue.isNotEmpty()) followUp.drainingKey = delivery.key
    notificationActionGeneration += 1L
    state = ConversationDictationState.Processing(delivery.sessionId, delivery.target)
    if (resume == null) ensureDurableSession(delivery.sessionId, delivery.target) else resume()
}

/**
 * Records that a send beside the slot ended without delivering. [resume] is the step that the slot would have run at
 * once, it waits until the send is back there. False when [sessionId] has the slot itself, so the caller runs the step.
 */
internal fun ConversationDictationController.settleAsideDelivery(
    sessionId: Long,
    resume: () -> Unit,
): Boolean {
    val delivery = asideDeliveries.of(sessionId) ?: return false
    if (delivery.resume == null) {
        conversationDictationDiagnostic("event=follow_up action=aside_ended aside_session=$sessionId")
        delivery.resume = resume
        // Nothing that is still running for this send may reserve its draft or hand its message over from here on.
        delivery.completion.validation.reset()
        delivery.completion.dispatch.cancelBeforeTransport()
    }
    // One is beside the slot only while another dictation has it, so this is a safeguard and not a path.
    returnAsideDelivery()
    return true
}

/** Whether the Send of [sessionId] can still end: it is being processed in the slot, or goes on beside it. */
internal fun ConversationDictationController.sendUnderWay(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.let { it.resume == null } ?: (state is ConversationDictationState.Processing)

/** A message that was handed over ends its dictation, in the session slot or beside it. */
internal fun ConversationDictationController.completeDelivery(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val delivery = asideDeliveries.of(sessionId)
    if (delivery == null) {
        complete(target)
        return
    }
    conversationDictationDiagnostic("event=session_finished outcome=completed aside_session=$sessionId")
    delivery.completion.dispatch.finishDispatch()
    asideDeliveries.remove(delivery)
    publishDraftRevision(target)
    clearConsumedFollowUpReply(target)
    // A recording for this chat waited for exactly this message, and the dictation in the slot may make way for it.
    if (!stepAsideForWaitingRecording()) promoteFollowUp(previousDelivered = true)
}

/**
 * The membership check of a send beside the slot has answered. A chat that is still there lets the send go on where it
 * is. Everything else, and a translation that was edited by hand meanwhile, is decided in the slot as for any other
 * dictation, and until then the words are kept in the draft where that is possible.
 */
internal fun ConversationDictationController.finishAsideValidation(
    delivery: ConversationDictationAsideDelivery,
    transcript: String,
    validation: ConversationDictationTargetValidation,
) {
    val sessionId = delivery.sessionId
    val target = delivery.target
    val gone = ConversationDictationTargetValidation.DefinitelyRemoved
    val locallyGone = completedTargetValidation(target, includeReply = false, removed = delivery.targetRemoved) == gone
    if (validation == gone || locallyGone) delivery.targetRemoved = true
    val available =
        validation == ConversationDictationTargetValidation.Available &&
            !delivery.targetRemoved &&
            !delivery.replyInvalidated &&
            targetAvailableForDrain(target)
    if (available && !editedTranslationHoldsSend(target)) {
        sendTranscriptOnFinish(sessionId, target, transcript)
        return
    }
    if (!available) recoverRecognizedDraftResult(sessionId, target, transcript)
    settleAsideDelivery(sessionId) { finishValidatedTranscript(sessionId, target, transcript, validation) }
}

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
 * Applies what a composer reports about its reply and its translation choice to the sends of its chat beside the slot,
 * with the rules of the slot's own dictation: a changed reply counts until the send took its draft, a changed
 * translation choice counts for a send that translates. [reply] is null when only the translation is reported.
 */
internal fun ConversationDictationController.noteAsideOriginChange(
    accountRef: String,
    groupIdHex: String,
    reply: ConversationDictationReplyOrigin? = null,
    translationChanged: Boolean = false,
) {
    asideDeliveries.all.filter { it.target.matchesConversation(accountRef, groupIdHex) }.forEach { delivery ->
        val target = delivery.target
        val sameReply = target.replyToMessageIdHex.equals(reply?.replyToMessageIdHex, ignoreCase = true)
        val replyChanged =
            reply != null &&
                !delivery.completion.dispatch.holdsDraft &&
                (reply.editingMessageId != null || !sameReply)
        if (replyChanged) delivery.replyInvalidated = true
        if (translationChanged && target.outgoingTranslation != null) delivery.translationInvalidated = true
    }
}

/** The reply and the open edit that a composer shows when it reports them. */
internal data class ConversationDictationReplyOrigin(
    val replyToMessageIdHex: String?,
    val editingMessageId: String?,
)

/** A remounted composer whose translation choice differs from the one a send beside the slot captured stops it. */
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
