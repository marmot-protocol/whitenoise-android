package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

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
 * Only a plain Send whose words are all recognized may leave the slot, and only once its membership check or its
 * dispatch is under way. Everything else needs the slot's own handling.
 */
private fun ConversationDictationController.canStepAside(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val validatingTranscript =
        completion.transcript.isNotBlank() && completion.validation.validationInProgress(sessionId)
    val underWay = validatingTranscript || completion.dispatch.launched
    val roomBeside = !asideDeliveries.full && !foregroundLease.releaseDeferred
    return underWay && roomBeside && sendsOnly(target) && transcribedInFull() && isPlainSend(sessionId, target)
}

/**
 * Whether the dictation was finished with Send for a message of its own, not into an edit or a provider's screen.
 * A Send that silence chose stays until its dispatch starts: App Lock or a call still turns it into a Paste before
 * that, and only the slot's dictation hears of them.
 */
private fun ConversationDictationController.sendsOnly(target: ConversationDictationTarget): Boolean =
    finishRequested &&
        (completion.intent.explicit || completion.dispatch.launched) &&
        requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
        target.mode == ConversationDictationMode.InApp &&
        target.editingMessageId == null

/** Whether no recognizer, recorder or audio of this dictation is left, so that the slot has nothing to do for it. */
private fun ConversationDictationController.transcribedInFull(): Boolean =
    generation.session == null &&
        !foregroundMicrophoneRequired &&
        retainedAudioFailure == null &&
        unresolvedRecognitionFailure == null &&
        !callerAudioHasPendingOr(true)

/** Whether no failure is being recovered, no recovery was saved and the Send need not keep its text for review. */
private fun ConversationDictationController.isPlainSend(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean =
    !recoveryHandedToComposer &&
        !draftTargetRemoved &&
        !completion.draftRecovery.owns(sessionId, target) &&
        followUp.blockedSendSessionId != sessionId

/**
 * Puts a send that waits beside the slot back into the free slot. One that is still on its way goes on there like any
 * other Send, with Paste and Cancel until its handover and under the foreground service again. A recording that waits
 * behind it owns those commands first, as behind any Send. One that ended without delivering runs the step that says
 * so, which leaves its words in the draft and shows the reason.
 */
internal fun ConversationDictationController.returnAsideDelivery() {
    // A recorder that is still closing keeps the slot until it reports that it is closed.
    if (state !is ConversationDictationState.Idle || foregroundLease.releaseDeferred) return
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
    makeWayAfterAsideSend()
    // One is beside the slot only while something else has it, so this is a safeguard and not a path.
    returnAsideDelivery()
    return true
}

/**
 * A send beside the slot has ended while a failed recording holds the slot. A recording that waited for that send
 * needs the slot now, so the failed one is set aside for its chat, as for any other recording that waits.
 */
private fun ConversationDictationController.makeWayAfterAsideSend() {
    val failed = state as? ConversationDictationState.Failed ?: return
    if (!foregroundMicrophoneRequired) makeWayForFollowUp(failed)
}

/** A send can finish in a recovery notice. Only a delivered message consumes the reply target. */
internal fun ConversationDictationController.completeDelivery(
    sessionId: Long,
    target: ConversationDictationTarget,
    delivered: Boolean = true,
) {
    val delivery = asideDeliveries.of(sessionId)
    if (delivery == null) {
        complete(target, delivered)
        return
    }
    conversationDictationDiagnostic("event=session_finished outcome=completed aside_session=$sessionId")
    delivery.completion.dispatch.finishDispatch()
    asideDeliveries.remove(delivery)
    publishDraftRevision(target)
    if (delivered) clearConsumedFollowUpReply(target) else followUp.undelivered += delivery.key
    // A recording for this chat waited for exactly this message, and what holds the slot may make way for it.
    if (stepAsideForWaitingRecording()) return
    makeWayAfterAsideSend()
    promoteFollowUp(previousDelivered = true)
}

/**
 * The membership check of a send beside the slot has answered. A chat that is still there lets the send go on where it
 * is. Everything else is decided here and now, and only shown in the slot: a refusal keeps the words in the draft and
 * stays a refusal, and a translation that was edited by hand meanwhile turns the Send into a Paste.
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
    when {
        !available -> {
            recoverRecognizedDraftResult(sessionId, target, transcript)
            settleAsideDelivery(sessionId) {
                fail(sessionId, target, ConversationDictationFailure.Unknown, retainedTranscript = transcript)
            }
        }
        editedTranslationHoldsSend(target) -> {
            // The words go into the draft now, before the chat's own Send is free again. The step below finds them.
            recoverRecognizedDraftResult(sessionId, target, transcript)
            settleAsideDelivery(sessionId) {
                conversationDictationDiagnostic("event=send_outcome outcome=retained reason=edited_translation")
                completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
                deliverTranscript(sessionId, target, transcript)
            }
        }
        else -> sendTranscriptOnFinish(sessionId, target, transcript)
    }
}

/** A recording that never opened its recorder starts afresh. If it cannot, a send beside the slot comes back. */
internal fun ConversationDictationController.startUnopenedFollowUp(
    queuedTarget: ConversationDictationTarget,
    draft: ConversationDictationDraftSnapshot?,
) {
    if (draft != null) {
        requestStart(
            queuedTarget.accountRef,
            queuedTarget.groupIdHex,
            draft.value,
            queuedTarget.replyToMessageIdHex,
            queuedTarget.restartChoice,
            queuedTarget.editingMessageId,
        )
    }
    returnAsideDelivery()
}
