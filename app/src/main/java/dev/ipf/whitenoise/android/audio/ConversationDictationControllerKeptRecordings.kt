package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_PARKED_RECOVERIES

/**
 * Settles the current failure so another recording can use the controller. An attempt without audio ends, and a
 * recording that was not transcribed is set aside for its chat. False means the failure still owns the controller:
 * its text is not saved, its microphone is closing, its send is uncertain or no more recordings can be kept.
 */
internal fun ConversationDictationController.settleCurrentFailure(): Boolean {
    (state as? ConversationDictationState.Failed)?.let { finishFailedToDraft(it.sessionId) }
    (state as? ConversationDictationState.Failed)?.let { keepComposerAudioForLater(composerReceipt(it)) }
    return state is ConversationDictationState.Idle
}

/** Whether [settleCurrentFailure] would end the current failure or set its recording aside instead of refusing. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.canMakeWayForRecording(
    failed: ConversationDictationState.Failed,
): Boolean =
    when (failedComposerPhase(failed)) {
        ConversationDictationComposerPhase.Ready -> true
        ConversationDictationComposerPhase.RemainingAudio -> parkedRecoveries.size < MAX_PARKED_RECOVERIES
        else -> false
    }

/** The receipt that the composer shows for the current failure. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.composerReceipt(
    failed: ConversationDictationState.Failed,
): ConversationDictationComposerAccess =
    ConversationDictationComposerAccess(
        failed.sessionId,
        notificationActionGeneration,
        ConversationDictationComposerPhase.RemainingAudio,
        failed.cause ?: failed.reason,
    )

/**
 * Pastes recovered text or ends an empty attempt; never treats an uncertain send as cancelled. Audio that was not
 * transcribed stays with the composer, which offers Retry and Discard for it.
 */
@Suppress("ReturnCount") // Each unsafe state keeps the failure exactly as it is.
internal fun ConversationDictationController.finishFailedToDraft(sessionId: Long) {
    val failed = failureToRetry()?.takeIf { it.sessionId == sessionId } ?: return
    if (failed.reason == ConversationDictationFailure.DeliveryUnknown || deliveryInProgress) return
    val recovery = recoverRecognizedDraftResult(sessionId, failed.target, failed.retainedTranscript)
    if (state !== failed) return
    val superseded = recovery == ConversationDictationDraftRecovery.Result.Superseded
    val textSafe = failed.retainedTranscript.isNullOrBlank() || recovery.draftRecovered || superseded
    if (!textSafe || foregroundMicrophoneRequired) return
    when (runCatching(platform::callerAudioHasPending).getOrNull()) {
        null -> Unit
        false -> cancelSession()
        true ->
            failed.copy(draftRecovered = recovery.draftRecovered, draftSuperseded = superseded).let { saved ->
                state = saved
                handRecoveryToComposer(saved)
            }
    }
}

/** Recovery actions are enabled only for the displayed current or parked recording. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.canRetryComposerAudio(
    access: ConversationDictationComposerAccess,
): Boolean {
    if (composerRecovery(access) != null) return canRetryRetainedAudio
    val failed = state as? ConversationDictationState.Failed
    val controllerFree =
        !foregroundMicrophoneRequired &&
            (state is ConversationDictationState.Idle || (failed != null && canTradePlaces(failed)))
    return controllerFree &&
        parkedRecoveries.any { it.isShownBy(access) && recoveryTargetAvailable(it.failure.target) }
}

/** Composer audio recovery is draft-only, including recordings explicitly kept for later. */
internal fun ConversationDictationController.retryComposerAudio(access: ConversationDictationComposerAccess) {
    if (restoreParkedRecovery(access)) {
        if (canRetryRetainedAudio) retry()
        return
    }
    composerRecovery(access)?.let {
        if (canRetryRetainedAudio) {
            completion.intent.reset()
            completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
            retry()
        }
    }
}

/** Only a current receipt can discard PCM; saved composer edits are never rewritten. */
internal fun ConversationDictationController.discardComposerAudio(access: ConversationDictationComposerAccess) {
    val parked = parkedRecoveries.firstOrNull { it.isShownBy(access) }?.failure
    (parked ?: composerRecovery(access))?.let(::discardFailedRecording)
}

/**
 * Discards the recording of [failed], which is the current one, set aside, or running again after Retry. Its words
 * stand in the draft or the edit by then, but the edit of a deleted message can save nothing, so the chat's draft
 * takes those first. While a draft refuses words that exist nowhere else, the recording stays.
 */
internal fun ConversationDictationController.discardFailedRecording(failed: ConversationDictationState) {
    val discarded = failed.sessionId
    failed.target?.let(::leaveDeletedEdit)
    val parked = parkedRecoveries.firstOrNull { it.failure.sessionId == discarded }
    val current = (state as? ConversationDictationState.Failed)?.takeIf { it.sessionId == discarded }
    val refused = (parked?.failure ?: current)?.let { refusesWords(it, parked?.draft ?: completion.draftRecovery) }
    if (refused == true) return
    if (parked != null) {
        discardParkedRecordings { it.failure.sessionId == discarded }
        // The place it frees may be the one that a failed recording in front of the queue was waiting for.
        (state as? ConversationDictationState.Failed)?.let { makeWayForFollowUp(it) }
    } else if (state.sessionId == discarded) {
        cancelSession()
    }
}

/** Tries again to save the words of [failed] that never reached its [draft]. True when the draft refuses them again. */
private fun ConversationDictationController.refusesWords(
    failed: ConversationDictationState.Failed,
    draft: ConversationDictationDraftRecovery,
): Boolean {
    val chatRemoved = draftTargetRemoved && state.sessionId == failed.sessionId
    val settled =
        failed.draftRecovered ||
            failed.draftSuperseded ||
            failed.reason == ConversationDictationFailure.DeliveryUnknown ||
            chatRemoved ||
            !recoveryTargetAvailable(failed.target)
    val words = failed.retainedTranscript?.takeUnless { settled || it.isBlank() } ?: return false
    if (draft.recover(failed.sessionId, failed.target, words)) publishDraftRevision(failed.target)
    return draft.writeRefused
}
