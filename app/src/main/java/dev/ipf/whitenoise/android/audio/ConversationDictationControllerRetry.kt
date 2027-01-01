package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROCESSING_TIMEOUT_MILLIS
import kotlinx.coroutines.launch

/** Why nothing may be tried again: the chat is gone, or the message may already be on its way. */
internal fun ConversationDictationController.retryRefusal(failed: ConversationDictationState.Failed): String? =
    when {
        draftTargetRemoved -> "target_removed"
        failed.reason == ConversationDictationFailure.DeliveryUnknown -> "delivery_unknown"
        else -> null
    }

/** The failure that Retry acts on. Speech for the edit of a deleted message is first pointed at the chat's draft. */
internal fun ConversationDictationController.failureToRetry(): ConversationDictationState.Failed? {
    val failed = state as? ConversationDictationState.Failed ?: return null
    if (leaveDeletedEdit(failed.target)) return state as? ConversationDictationState.Failed
    if (retryRefusal(failed) != null) return failed
    // A fresh start validates against the mounted composer, which can still show the deleted reply.
    if (failed.retainedTranscript.isNullOrBlank() && !callerAudioHasPendingOr(true)) return failed
    val reachable = reachableTarget(failed.sessionId, failed.target)
    if (reachable == failed.target) return failed
    return failed.copy(target = reachable, reason = failed.reason.forRecoveryTarget(changed = true)).also { state = it }
}

/** Revalidates retained text without upgrading an automatic completion to an explicit Send. */
internal fun ConversationDictationController.retryRetainedTranscript(
    failed: ConversationDictationState.Failed,
    transcript: String,
) {
    if (recoveryHandedToComposer) return
    conversationDictationDiagnostic("event=retry path=retained_transcript")
    val retrySend =
        failed.reason == ConversationDictationFailure.SendBlocked ||
            requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
    val automatic = !completion.intent.explicit
    completion.intent.reset()
    val retryMode =
        if (retrySend) {
            // A saved recovery that was edited stops above in retainSupersededSendDraft; an
            // unsaved transcript is sent with the composer as it is now, like the first Send.
            ConversationDictationDeliveryMode.SendOnFinish
        } else {
            ConversationDictationDeliveryMode.PasteIntoDraft
        }
    completion.intent.choose(retryMode, automatic = automatic)
    finishRequested = true
    state = ConversationDictationState.Processing(failed.sessionId, failed.target)
    validateAndDeliverTranscript(failed.sessionId, failed.target, transcript)
}

/** Keeps an intentionally edited saved draft and its original deadline without restarting recovery. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.retainSupersededSendDraft(
    failed: ConversationDictationState.Failed,
    pendingAudio: Boolean,
): Boolean {
    val hasBlockedText =
        failed.reason == ConversationDictationFailure.SendBlocked && !failed.retainedTranscript.isNullOrBlank()
    if (!hasBlockedText) return false
    val savedBefore =
        completion.draftRecovery.hasSavedTranscript(
            failed.sessionId,
            failed.target,
            failed.retainedTranscript,
            requireVerifiedRecovery = false,
        )
    if (!savedBefore || canRetryRecoveredSend) return false
    if (pendingAudio) return false
    val recovery = recoverRecognizedDraftResult(failed.sessionId, failed.target, failed.retainedTranscript)
    if (state !== failed) return true
    state =
        failed.copy(
            draftRecovered = recovery.draftRecovered,
            draftSuperseded = recovery == ConversationDictationDraftRecovery.Result.Superseded,
        )
    if (recovery == ConversationDictationDraftRecovery.Result.Unavailable) {
        pendingForegroundRecoverySessionId = failed.sessionId
        reattachForegroundRecoveryAfterClosure()
    } else if (!foregroundMicrophoneRequired) {
        releaseDurableSessionLease()
    }
    return true
}

/** Retranscribes the sealed audio while preserving its original completion intent. */
internal fun ConversationDictationController.retryRetainedCallerAudio(failed: ConversationDictationState.Failed) {
    val waiting = ConversationDictationState.Starting(failed.sessionId, failed.target)
    state = waiting
    armCallerAudioDrainTimeout(failed.sessionId, failed.target)
    // Retry starts a fresh finish measurement; the failed attempt's clock was cleared when it failed.
    finishTiming.tap(elapsedRealtime())
    // Foreground promotion can complete during closure. The pending restart keeps it from draining early.
    val waitingRestart = restart.reserve()
    val resume: () -> Unit = resume@{
        if (state !== waiting || !restart.consume(waitingRestart)) return@resume
        takeCaptureEnd(failed.sessionId)
        recognition.resetFailure()
        val failure = failed.cause ?: failed.reason
        val delayMillis =
            failure.retainedCallerAudioRetryDelayMillis(if (failure.hasProviderCapacityBackoff) 1 else 0)
        conversationDictationDiagnostic(
            "event=caller_audio_retry_requested source=failure delay_ms=$delayMillis",
        )
        if (delayMillis == 0L) {
            startRecognition(failed.sessionId, failed.target)
        } else {
            scheduleRetainedCallerAudioRetry(failed.sessionId, failed.target, delayMillis)
            // Promotion acknowledgment cannot start recognition before this timer completes.
            ensureDurableSession(failed.sessionId, failed.target)
        }
    }
    // A mute report may arrive with the last read. Native release can take longer than sealing.
    val waitingForSeal =
        foregroundMicrophoneRequired && runCatching { platform.whenCallerAudioSealed(resume) }.getOrNull() != false
    if (!waitingForSeal) resume()
}

/**
 * Whether a recognized chunk still has somewhere to go. Losing a selected message stops an automatic second hearing
 * after capture ends. A user's Retry writes to the surviving chat draft.
 */
internal fun ConversationDictationController.canContinueInto(
    target: ConversationDictationTarget,
    justHeardAgainWithAudioPending: Boolean = false,
): Boolean {
    val hearingAgain = recognition.secondHearing.inProgress || justHeardAgainWithAudioPending
    val removedDuringSecondHearing = finishRequested && hearingAgain && messageGone(target)
    return !removedDuringSecondHearing &&
        (
            runCatching { recordingTargetAvailable(target) }.getOrDefault(false) ||
                (
                    finishRequested &&
                        recoveryHandedToComposer &&
                        completedTargetValidation(target, includeReply = false) !=
                        ConversationDictationTargetValidation.DefinitelyRemoved
                )
        )
}

/** Ends the take because its target is gone. Audio that nobody has recognized yet stays for Retry. */
internal fun ConversationDictationController.endWithoutTarget(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (runCatching(platform::callerAudioHasPending).getOrDefault(false)) {
        if (!validateDeletedReplyRecovery(sessionId, target)) {
            failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.Unknown)
        }
    } else {
        fail(
            sessionId,
            target,
            ConversationDictationFailure.Unknown,
            captureEnd = DictationFailureCapture.Cancel,
            retainedTranscript = accumulatedTranscript.trim(),
        )
    }
}

/** Checks whether a deleted reply still has a chat where the recognized prefix can be kept. */
@Suppress("ReturnCount")
private fun ConversationDictationController.validateDeletedReplyRecovery(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val validator = targetValidator ?: return false
    val scope = targetValidationScope ?: return false
    if (!finishRequested || accumulatedTranscript.isBlank() || !replyMessageGone(target)) return false
    val validation = completion.validation
    val token = validation.beginValidation(sessionId) ?: return true
    completion.replyDeleted = true
    cancelPendingRestart()
    recognitionDeadlines.clearSession()
    clearRecognitionGeneration(cancel = false)
    state = ConversationDictationState.Processing(sessionId, target)
    scope.launch {
        val result = validation.validate(PROCESSING_TIMEOUT_MILLIS, validator, target)
        if (!validation.finishValidation(token) || state.sessionId != sessionId) return@launch
        if (result == ConversationDictationTargetValidation.DefinitelyRemoved) {
            onTargetRemoved(target.accountRef, target.groupIdHex)
        } else {
            failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.Unknown)
        }
    }
    return true
}

/** Bounds exact-chunk recovery, then completes safe accumulated text through the chosen action. */
internal fun ConversationDictationController.retryRetainedCallerAudioOrFail(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationFailure,
) {
    val delayMillis = failure.retainedCallerAudioRetryDelayMillis(recognition.capacityAttempts)
    conversationDictationDiagnostic(
        "event=caller_audio_retry_scheduled failure=${failure.name} delay_ms=$delayMillis",
    )
    finishTiming.retryScheduled()
    if (delayMillis == 0L) {
        startRecognition(sessionId, target)
    } else {
        scheduleRetainedCallerAudioRetry(sessionId, target, delayMillis)
    }
}

/** Lets a disconnected or still-busy provider release capacity without dropping sealed PCM. */
internal fun ConversationDictationController.scheduleRetainedCallerAudioRetry(
    sessionId: Long,
    target: ConversationDictationTarget,
    delayMillis: Long,
) {
    if (state.sessionId != sessionId || !finishRequested) {
        conversationDictationDiagnostic("event=caller_audio_retry_skipped reason=state")
        return
    }
    cancelPendingRestart()
    state = ConversationDictationState.Starting(sessionId, target)
    val scheduledRestartId = restart.reserve()
    restart.install(
        scheduledRestartId,
        scheduleTimeout(delayMillis) {
            val ownsScheduledRestart =
                state.sessionId == sessionId &&
                    state is ConversationDictationState.Starting &&
                    restart.consume(scheduledRestartId)
            if (ownsScheduledRestart && finishRequested) {
                if (runCatching(platform::callerAudioHasPending).getOrDefault(false)) {
                    startRecognition(sessionId, target)
                } else {
                    finalizeAccumulatedTranscript(sessionId, target)
                }
            }
        },
    )
}

/** Keeps sealed PCM for Retry after microphone closure. A silenced recorder leaves any recovered words for review. */
internal fun ConversationDictationController.failWithRetainedCallerAudio(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationFailure,
    recognizedTranscript: String? = null,
    draftOnly: Boolean = false,
) {
    if (state.sessionId != sessionId) return
    // Recorder or service teardown may report a second failure while this chat is still being checked.
    if (completion.replyDeleted && completion.validation.validationInProgress(sessionId)) return
    val wasExplicitSend = explicitSendRequested
    if (draftOnly) {
        completion.intent.reset()
        completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    }
    val reachable = reachableTarget(sessionId, target)
    conversationDictationDiagnostic(
        "event=session_failed failure=${failure.name} retained_audio=true " +
            "retained_transcript=${accumulatedTranscript.isNotBlank()}",
    )
    recognitionDeadlines.cancelGeneration()
    recognitionDeadlines.clearSession()
    cancelPendingRestart()
    clearRecognitionGeneration(cancel = false)
    val drainAlreadyExpired = finishRequested && failure == ConversationDictationFailure.TimedOut
    finishRequested = true
    retainedAudioFailure = failure
    finishTiming.reset()
    val retained = recognizedTranscript ?: accumulatedTranscript.trim().ifBlank { null }
    // An explicit Send requests the whole recording, never automatic submission of a prefix.
    val recovery = recoverRecognizedDraftResult(sessionId, reachable, retained)
    if (state.sessionId != sessionId) return
    val blockedSendNoticePublished = publishBlockedSendNotice(sessionId, retained, failure, wasExplicitSend)
    if (!recovery.draftRecovered && recovery != ConversationDictationDraftRecovery.Result.Superseded) {
        recoveryHandedToComposer = false
    }
    val failed =
        ConversationDictationState.Failed(
            sessionId = sessionId,
            target = reachable,
            reason =
                if (requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
                    !retained.isNullOrBlank()
                ) {
                    ConversationDictationFailure.SendBlocked
                } else {
                    failure.forRecoveryTarget(changed = reachable != target)
                },
            retainedTranscript = retained,
            cause =
                failure.takeIf {
                    requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
                        !retained.isNullOrBlank()
                },
            recognitionIncomplete = true,
            draftRecovered = recovery.draftRecovered,
            draftSuperseded = recovery == ConversationDictationDraftRecovery.Result.Superseded,
            blockedSendNoticePublished = blockedSendNoticePublished,
        )
    state = failed
    notificationActionGeneration += 1L
    protectRetainedRecovery(failed)
    unseenRecoverySessions += sessionId
    // Said first, because closing can set this recording aside for a dictation that already waits its turn.
    mentionUnseenRecovery()
    closeRecoveryCapture(failed, drainAlreadyExpired)
}
