package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_PARKED_RECOVERIES

/** One recording set aside in memory with everything a later Retry needs. */
internal data class ParkedRecovery(
    val failure: ConversationDictationState.Failed,
    val audio: ConversationDictationParkedAudio,
    val draft: ConversationDictationDraftRecovery,
    val actionGeneration: Long,
    val recognition: ConversationDictationRecognitionCoordinator.Snapshot,
)

/** Whether this chat has a recording set aside that was never transcribed. */
internal fun ConversationDictationController.hasParkedComposerAudio(
    accountRef: String,
    groupIdHex: String,
): Boolean = ConversationDictationKey.from(accountRef, groupIdHex) in parkedRecoveries

/** Paste recovered text or end an empty attempt; never treat an uncertain send as cancelled. */
internal fun ConversationDictationController.finishFailedToDraft(sessionId: Long) {
    val failed = (state as? ConversationDictationState.Failed)?.takeIf { it.sessionId == sessionId } ?: return
    if (failed.reason == ConversationDictationFailure.DeliveryUnknown || deliveryInProgress) return
    val recovery = recoverRecognizedDraftResult(sessionId, failed.target, failed.retainedTranscript)
    if (state !== failed) return
    val textSafe =
        failed.retainedTranscript.isNullOrBlank() ||
            recovery.draftRecovered ||
            recovery == ConversationDictationDraftRecovery.Result.Superseded
    val captureSafe =
        !foregroundMicrophoneRequired &&
            runCatching(platform::callerAudioHasPending).getOrNull() != null
    if (textSafe && captureSafe) cancelSession()
}

/** Recovery actions are enabled only for the displayed current or parked recording. */
internal fun ConversationDictationController.canRetryComposerAudio(
    access: ConversationDictationComposerAccess,
): Boolean {
    if (composerRecovery(access) != null) return canRetryRetainedAudio
    if (state !is ConversationDictationState.Idle || foregroundMicrophoneRequired) return false
    return parkedRecoveries.values.any {
        it.failure.sessionId == access.sessionId &&
            it.actionGeneration == access.actionGeneration &&
            runCatching { targetAvailable(it.failure.target) }.getOrDefault(false)
    }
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

/** Only a confirmed, current receipt can discard PCM; saved composer edits are never rewritten. */
internal fun ConversationDictationController.discardComposerAudio(access: ConversationDictationComposerAccess) {
    val parked =
        parkedRecoveries.entries.firstOrNull {
            it.value.failure.sessionId == access.sessionId && it.value.actionGeneration == access.actionGeneration
        }
    if (parked != null) {
        parkedRecoveries.remove(parked.key)?.audio?.discard()
        return
    }
    composerRecovery(access)?.let { cancelSession() }
}

/** Keeps closed audio under its origin while releasing the active session for another recording. */
@Suppress("ReturnCount") // Refuse each unsafe transfer before changing either owner.
internal fun ConversationDictationController.keepComposerAudioForLater(
    access: ConversationDictationComposerAccess,
): Boolean {
    val failed = state as? ConversationDictationState.Failed ?: return false
    val ownsFailure =
        access.sessionId == failed.sessionId && access.actionGeneration == notificationActionGeneration
    val safeToKeep =
        !foregroundMicrophoneRequired &&
            failed.reason != ConversationDictationFailure.DeliveryUnknown &&
            !hasUnrecoveredTranscript
    if (!ownsFailure || !safeToKeep) return false
    val key = ConversationDictationKey.from(failed.target.accountRef, failed.target.groupIdHex)
    val pendingAudio = runCatching(platform::callerAudioHasPending).getOrNull() ?: return false
    if (!pendingAudio) {
        cancelSession()
        return true
    }
    if (parkedRecoveries.size >= MAX_PARKED_RECOVERIES || key in parkedRecoveries) return false
    val audio = runCatching(platform::parkCallerAudio).getOrNull() ?: return false
    parkedRecoveries[key] =
        ParkedRecovery(
            failed,
            audio,
            completion.parkDraftRecovery(),
            notificationActionGeneration,
            recognition.snapshot(),
        )
    retainedAudioFailure = null
    clearRecognitionSession(cancel = false)
    resetTranscriptSession()
    recoveryHandedToComposer = false
    state = ConversationDictationState.Idle
    promoteFollowUp(previousDelivered = false)
    return true
}
