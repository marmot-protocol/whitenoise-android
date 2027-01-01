package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.RETAINED_RECOVERY_TIMEOUT_MILLIS

/** Recorder closure has its own deadline so a recognition retry cannot disarm it. */
internal fun ConversationDictationController.closeRecoveryCapture(
    failed: ConversationDictationState.Failed,
    drainAlreadyExpired: Boolean,
    captureAlreadyDiscarded: Boolean = false,
) {
    val sessionId = failed.sessionId
    val captureGeneration = captureClosureGeneration
    val token = notificationSessionToken
    val onClosed: () -> Unit = {
        finishPlaybackInterruption(sessionId)
        acknowledgeCaptureClosed(sessionId, captureGeneration)
        val currentFailure =
            (state as? ConversationDictationState.Failed)?.takeIf {
                it.sessionId == sessionId &&
                    captureClosureGeneration == captureGeneration &&
                    notificationSessionToken == token
            }
        if (currentFailure != null) {
            val retainedAudio = runCatching(platform::callerAudioHasPending).getOrDefault(true)
            handRecoveryToComposer(currentFailure)
            makeWayForFollowUp(currentFailure)
            if (!retainedAudio && currentFailure.retainedTranscript.isNullOrBlank()) releaseDurableSessionLease()
        }
    }
    captureClosureTimeoutHandle?.cancel()
    captureClosureTimeoutHandle =
        diagnosticTimeout(
            sessionId,
            CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS,
            "caller_audio_failure_close",
            isCurrent = {
                state.sessionId == sessionId &&
                    captureClosureGeneration == captureGeneration &&
                    foregroundMicrophoneRequired
            },
            callback = {
                if (state === failed) {
                    completion.intent.reset()
                    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
                    handRecoveryToComposer(failed)
                }
                requestForcedRecoveryCaptureClosure(onClosed, acknowledgeAbsentCapture = !captureAlreadyDiscarded)
            },
        )
    // Discard/destroy already registered the real closure callback. A provider-owned
    // capture cannot be declared closed just because there is no caller-audio recorder.
    if (captureAlreadyDiscarded) return
    val platformOwnsClosure = runCatching { platform.finishCallerAudioCapture(onClosed) }.getOrNull()
    if (platformOwnsClosure == false) {
        onClosed()
    } else if (drainAlreadyExpired) {
        // The drain deadline cannot stand in for an actual recorder-closure acknowledgement.
        requestForcedRecoveryCaptureClosure(onClosed)
    }
}

/**
 * A dictation already waiting its turn needs the controller, so the failed recording is set aside for its chat.
 * Without one the failure keeps its foreground protection and its notification with Retry and Discard.
 */
internal fun ConversationDictationController.makeWayForFollowUp(failed: ConversationDictationState.Failed) {
    if (!recordingNeedsSlot() || state !== failed) return
    if (runCatching(platform::callerAudioHasPending).getOrNull() != true) return
    if (!keepComposerAudioForLater(composerReceipt(failed))) {
        conversationDictationDiagnostic(
            "event=recovery_owner_release session=${failed.sessionId} outcome=protected",
        )
    }
}

/** Whether these words reached no draft, so that ending the session would destroy their only copy. */
internal fun ConversationDictationController.holdsOnlyCopy(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
): Boolean = transcript.isNotBlank() && !completion.draftRecovery.hasSavedTranscript(sessionId, target, transcript)

/**
 * Discard on the card means the recording that the card offers, never one that waits its turn behind it. The card stays
 * while Retry recognizes that recording again, so the recording can also be running.
 */
internal fun ConversationDictationController.discardOfferedRecording() {
    if (recoveryHandedToComposer) discardFailedRecording(state)
}

/** Whether [target] is the dictation whose chat is gone. A recording that waits in another chat is not affected. */
internal fun ConversationDictationController.lostTheChatOf(target: ConversationDictationTarget): Boolean {
    val current = state.target
    return draftTargetRemoved && current == target
}

/**
 * Mentions every failed recording that still waits once, as soon as someone who can read it has landed somewhere else
 * than in its chat. Until the shell knows where that is, nothing is said: the chat that was open before proves nothing.
 * In its own chat the composer offers the recording and reports with [onRecoverySeen] when someone has seen exactly
 * its card. While something covers or replaces that card, the notice is neither shown nor used up.
 * Words whose chat is gone wait in the shell itself, so no chat is named for them.
 */
internal fun ConversationDictationController.mentionUnseenRecovery() {
    val place = landing ?: return
    unseenRecoverySessions.removeAll { sessionId ->
        val waiting = waitingFailure(sessionId)
        when {
            waiting == null -> true
            place.shows(waiting.target) -> false
            else -> onRecoveryElsewhere(waiting.target)
        }
    }
}

/** Absence of a capture permits closure; an exception proves no such absence. */
internal fun ConversationDictationController.requestForcedRecoveryCaptureClosure(
    onClosed: () -> Unit,
    acknowledgeAbsentCapture: Boolean = true,
) {
    runCatching { platform.forceCallerAudioCaptureClosure(onClosed) }
        .onSuccess { ownsClosure -> if (!ownsClosure && acknowledgeAbsentCapture) onClosed() }
        .onFailure {
            conversationDictationDiagnostic("event=caller_audio_force_close_failed type=${it.javaClass.simpleName}")
        }
}

/**
 * Only a verified save or respected editor change can release completion controls. A recording without any
 * recognized text has nothing to save, so its audio alone moves to the composer's Retry and Discard.
 */
internal fun ConversationDictationController.handRecoveryToComposer(failed: ConversationDictationState.Failed) {
    if (state !== failed ||
        failed.reason == ConversationDictationFailure.DeliveryUnknown
    ) {
        return
    }
    val audioOnly = failed.retainedTranscript.isNullOrBlank() && callerAudioHasPendingOr(false)
    if (!failed.draftRecovered && !failed.draftSuperseded && !audioOnly) {
        recoveryHandedToComposer = false
        return
    }
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    if (!foregroundMicrophoneRequired && !runCatching(platform::callerAudioHasPending).getOrDefault(true)) {
        retainedAudioFailure = null
        recoveryHandedToComposer = false
        clearRecognitionSession(cancel = false)
        completion.draftRecovery.reset()
        resetTranscriptSession()
        state = ConversationDictationState.Idle
    } else if (!recoveryHandedToComposer) {
        recoveryHandedToComposer = true
        notificationActionGeneration += 1L
    }
    if (!foregroundMicrophoneRequired) makeWayForFollowUp(failed)
    promoteFollowUp(previousDelivered = false)
}

/** Bounds foreground protection without treating elapsed time as permission to destroy recovery data. */
internal fun ConversationDictationController.protectRetainedRecovery(failed: ConversationDictationState.Failed) {
    if (recoveryProtectionExpired || recoveryDeadlineElapsedMillis != null) return
    if (failed.retainedTranscript.isNullOrBlank() &&
        !runCatching(platform::callerAudioHasPending).getOrDefault(true)
    ) {
        return
    }
    recoveryDeadlineElapsedMillis = elapsedRealtime() + RETAINED_RECOVERY_TIMEOUT_MILLIS
    recoveryTimeoutHandle =
        scheduleTimeout(RETAINED_RECOVERY_TIMEOUT_MILLIS) {
            if ((state as? ConversationDictationState.Failed)?.sessionId == failed.sessionId) {
                expireRetainedRecoveryIfDue()
            }
        }
}

/** Sleep can expire the service lease, but only a user decision or acknowledgment consumes PCM. */
internal fun ConversationDictationController.expireRetainedRecoveryIfDue() {
    val deadline = recoveryDeadlineElapsedMillis ?: return
    if (state !is ConversationDictationState.Failed || elapsedRealtime() < deadline) return
    recoveryDeadlineElapsedMillis = null
    recoveryTimeoutHandle?.cancel()
    recoveryTimeoutHandle = null
    recoveryProtectionExpired = true
    pendingForegroundRecoverySessionId = null
    notificationActionGeneration += 1L
    if (!foregroundMicrophoneRequired) releaseDurableSessionLease()
    discardFollowUps("recovery_expired")
    onRecoveryExpired()
}

/** Native closure releases an expired lease even when its timeout already ran during teardown. */
internal fun ConversationDictationController.releaseExpiredRecoveryProtection() {
    expireRetainedRecoveryIfDue()
    if (recoveryProtectionExpired && !foregroundMicrophoneRequired) releaseDurableSessionLease()
}
