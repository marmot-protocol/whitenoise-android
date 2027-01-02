package dev.ipf.whitenoise.android.audio

/** Stops a fresh Retry if its reply selection changes before the recognizer starts. */
internal fun ConversationDictationController.abortUnavailableFreshReplyRetry(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    if (restart.freshReplyRetryFailure == null || state.sessionId != sessionId) return false
    if (targetAvailableForDrain(target)) return false
    abortSessionPreservingTranscript("target_unavailable")
    return true
}

internal fun ConversationDictationController.cancelSession() {
    clearMicrophoneRecovery()
    recoveryHandedToComposer = false
    retainedAudioFailure = null
    completion.draftRecovery.reset()
    if (state.sessionId != null) conversationDictationDiagnostic("event=session_finished outcome=cancelled")
    if (state is ConversationDictationState.CheckingProvider) {
        emitReadiness(ConversationDictationReadinessPhase.Cancelled)
    }
    clearRecognitionSession(cancel = true)
    resetTranscriptSession()
    state = ConversationDictationState.Idle
    promoteFollowUp(previousDelivered = false)
}

/**
 * Ends a running dictation for [reason], which nobody chose here, and keeps its words and its recording. That includes
 * one which silence completed. After an explicit Send or Paste, capture is already sealed, so the chosen action
 * continues under its own drain deadline. This deliberately narrows #3401 to choices the user did not make.
 */
internal fun ConversationDictationController.interruptDictation(reason: String) {
    sealFollowUp()
    if (!inActiveRecognitionState || deliveryLaunched) return
    val checkingRecoveryChat =
        completion.replyDeleted && state.sessionId?.let(completion.validation::validationInProgress) == true
    if (finishRequested && (completion.intent.explicit || checkingRecoveryChat)) {
        // Nothing outside can change the sealed speech, so finish the user's chosen action.
        conversationDictationDiagnostic("event=${reason}_after_finish action=continued")
        return
    }
    completion.validation.reset()
    completion.dispatch.cancelBeforeTransport()
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    unresolvedRecognitionFailure = ConversationDictationFailure.Interrupted
    abortSessionPreservingTranscript(reason)
}

/** Handles involuntary teardown without routing already recognized text through cancellation. */
internal fun ConversationDictationController.abortSessionPreservingTranscript(reason: String) {
    if (awaitingRecoveryMembership()) {
        conversationDictationDiagnostic("event=session_abort reason=$reason action=waiting_for_membership")
        return
    }
    conversationDictationDiagnostic(
        "event=session_abort reason=$reason accepted=${!sendHoldsDraft} " +
            "has_text=${accumulatedTranscript.isNotBlank() || completion.transcript.isNotBlank()}",
    )
    if (sendHoldsDraft) {
        conversationDictationDiagnostic("event=session_abort accepted=false reason=delivery_in_progress")
        return
    }
    abortKeepingRecognizedWords(reason)
}

/** Keeps recognized words or pending caller audio when teardown is safe to proceed. */
private fun ConversationDictationController.abortKeepingRecognizedWords(reason: String) {
    val current = state
    val sessionId = current.sessionId
    val target = current.target
    val transcript = accumulatedTranscript.trim().ifBlank { completion.transcript.trim() }
    val emptyFailure = emptyAbortFailure(reason, target)
    if (sessionId != null &&
        target != null &&
        runCatching(platform::callerAudioHasPending).getOrDefault(true)
    ) {
        failWithRetainedCallerAudio(
            sessionId,
            target,
            unresolvedRecognitionFailure ?: ConversationDictationFailure.Unknown,
            recognizedTranscript = transcript.ifBlank { null },
        )
    } else if (transcript.isNotBlank() && sessionId != null && target != null) {
        if (completion.dispatch.dispatchedSessionId == sessionId) {
            retainUndeliveredTranscript(sessionId, target, transcript)
        } else {
            preserveTranscriptInLatestDraft(
                sessionId,
                target,
                transcript,
                failureCause = interruptedTranscriptFailure(),
            )
        }
    } else if (sessionId != null && target != null && emptyFailure != null) {
        fail(
            sessionId,
            target,
            emptyFailure,
            captureEnd = DictationFailureCapture.CancelIncomplete,
        )
    } else {
        cancelSession()
    }
}

/** Keeps recovery in its session until the deleted reply's membership check can settle it. */
private fun ConversationDictationController.awaitingRecoveryMembership(): Boolean =
    finishRequested &&
        completion.replyDeleted &&
        completion.transcript.isBlank() &&
        state.sessionId?.let(completion.validation::validationInProgress) == true

private fun ConversationDictationController.emptyAbortFailure(
    reason: String,
    target: ConversationDictationTarget?,
): ConversationDictationFailure? =
    unresolvedRecognitionFailure?.takeIf { it == ConversationDictationFailure.Interrupted }
        ?: restart.freshReplyRetryFailure?.takeIf {
            reason == "target_unavailable" && target != null && recoveryTargetAvailable(target)
        }

internal fun ConversationDictationController.interruptedTranscriptFailure(): ConversationDictationFailure? {
    val incomplete =
        generation.session != null ||
            unresolvedRecognitionFailure != null ||
            runCatching(platform::callerAudioHasPending).getOrDefault(true)
    return if (incomplete) unresolvedRecognitionFailure ?: ConversationDictationFailure.Unknown else null
}
