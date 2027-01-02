package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROCESSING_TIMEOUT_MILLIS

/**
 * Preserves origin validation while the user explicitly chooses what to do with recovered text. Text whose chat is
 * gone has no destination left, so it stays exactly as it is shown.
 */
internal fun ConversationDictationController.deliverRetainedTranscript(
    failed: ConversationDictationState.Failed,
    mode: ConversationDictationDeliveryMode,
) {
    if (draftTargetRemoved) {
        conversationDictationDiagnostic(
            "event=completion_action action=${mode.name} source=explicit accepted=false reason=target_removed",
        )
        return
    }
    if (mode == ConversationDictationDeliveryMode.SendOnFinish) {
        completion.dispatch.resetBlockedNotice()
        // The person reviewed exactly this text, so the end of its recorder no longer holds it back.
        followUp.blockedSendSessionId = null
    }
    recoveryTimeoutHandle?.cancel()
    recoveryTimeoutHandle = null
    recoveryDeadlineElapsedMillis = null
    recoveryProtectionExpired = false
    pendingForegroundRecoverySessionId = null
    notificationActionGeneration += 1L
    completion.intent.reset()
    completion.intent.choose(mode)
    finishRequested = true
    state = ConversationDictationState.Processing(failed.sessionId, failed.target)
    validateAndDeliverTranscript(failed.sessionId, failed.target, requireNotNull(failed.retainedTranscript))
}

/** Completes the owned session with its captured paste-or-send policy. */
@Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod")
internal fun ConversationDictationController.stopWithDeliveryMode(
    deliveryMode: ConversationDictationDeliveryMode?,
    automatic: Boolean = false,
) {
    if (followUpTakesCompletion(deliveryMode, automatic) || launchedSendTakesCompletion(deliveryMode, automatic)) return
    expireRetainedRecoveryIfDue()
    val captureGeneration = captureClosureGeneration
    val current = state
    val action = deliveryMode?.name ?: "Done"
    val source = if (automatic) "automatic" else "explicit"
    val replacingValidation = replacesCompletedTranscriptValidation(current.sessionId, deliveryMode)
    if (
        !inActiveRecognitionState ||
        !completion.intent.choose(deliveryMode, automatic)
    ) {
        conversationDictationDiagnostic(
            "event=completion_action action=$action source=$source accepted=false reason=state",
        )
        return
    }
    // A result for the old choice must not deliver or reject the replacement choice.
    if (replacingValidation) completion.validation.reset()
    conversationDictationDiagnostic("event=completion_action action=$action source=$source accepted=true")
    finishTiming.tap(elapsedRealtime())
    // Capture is already sealed by the silence endpoint; only the delivery choice changes.
    if (finishRequested) {
        if (replacingValidation) {
            // Re-evaluate the latest policy against the same completed transcript.
            // Paste remains local; a replacement Send gets a fresh validation token.
            validateAndDeliverTranscript(
                requireNotNull(current.sessionId),
                requireNotNull(current.target),
                completion.transcript,
            )
        }
        return
    }
    if (platform.callerAudioHasPending()) {
        armCallerAudioDrainTimeout(requireNotNull(current.sessionId), requireNotNull(current.target))
    }
    if (foregroundLease.active && !foregroundLease.ready) {
        finishRequested = true
        finishBeforeServiceIsReady(requireNotNull(current.sessionId), requireNotNull(current.target))
        return
    }
    if (current is ConversationDictationState.Processing) {
        finishRequested = true
        silenceTimeoutHandle?.cancel()
        silenceTimeoutHandle = null
        val sessionId = current.sessionId
        val target = current.target
        val generationId = generation.activeId
        if (generationId == null) {
            sealAndDrainCallerAudio(sessionId, target)
        } else {
            stopActiveGenerationCapture(sessionId, target, generationId, captureGeneration)
        }
        return
    }
    if (current !is ConversationDictationState.Starting && current !is ConversationDictationState.Listening) return
    val sessionId = current.sessionId ?: return
    val target = current.target ?: return
    finishRequested = true
    cancelPendingRestart()
    silenceTimeoutHandle?.cancel()
    silenceTimeoutHandle = null
    silenceDeadlineElapsedMillis = null
    val generationId = generation.activeId
    if (generationId == null) {
        sealAndDrainCallerAudio(sessionId, target)
        return
    }
    if (
        accumulatedTranscript.isNotBlank() &&
        !generation.hasSpeech &&
        !platform.callerAudioHasPending()
    ) {
        clearRecognitionGeneration(
            cancel = true,
            onAudioCaptureFinished = { finishPlaybackInterruption(sessionId) },
        )
        finalizeAccumulatedTranscript(sessionId, target)
        return
    }
    enterGenerationProcessing(sessionId, target, generationId)
    stopActiveGenerationCapture(sessionId, target, generationId, captureGeneration)
}

/** Whether the new choice replaces an in-flight check for a completed transcript. */
private fun ConversationDictationController.replacesCompletedTranscriptValidation(
    sessionId: Long?,
    mode: ConversationDictationDeliveryMode?,
): Boolean {
    val previousMode = requestedDeliveryMode ?: ConversationDictationDeliveryMode.PasteIntoDraft
    val nextMode = mode ?: ConversationDictationDeliveryMode.PasteIntoDraft
    return previousMode != nextMode &&
        completion.transcript.isNotBlank() &&
        sessionId?.let(completion.validation::validationInProgress) == true
}

/**
 * Moves the session to processing and arms the processing deadline for this generation. While the microphone keeps
 * recording, the end of speech is no answer either, so the limit for an answer runs on or starts here if none ran.
 */
internal fun ConversationDictationController.enterGenerationProcessing(
    sessionId: Long,
    target: ConversationDictationTarget,
    generationId: Long,
) {
    state = ConversationDictationState.Processing(sessionId, target)
    if (!finishRequested && generation.callerAudioEndpointingActive) {
        armLiveAnswerTimeout(sessionId, target, generationId)
        return
    }
    armGenerationTimeout(
        sessionId,
        generationId,
        PROCESSING_TIMEOUT_MILLIS,
        ConversationDictationRecognitionDeadlines.GenerationPhase.Processing,
    ) {
        expireRecognition(sessionId, target)
    }
}

/** Stops capture for the active generation and fails or retains the transcript if stopping throws. */
private fun ConversationDictationController.stopActiveGenerationCapture(
    sessionId: Long,
    target: ConversationDictationTarget,
    generationId: Long,
    captureGeneration: Long,
) {
    runCatching {
        generation.session?.stop {
            acknowledgeCaptureClosed(sessionId, captureGeneration)
            if (owns(sessionId, generationId)) {
                finishPlaybackInterruption(sessionId)
            }
        }
    }.onFailure { failOrRetainTranscript(sessionId, target, ConversationDictationFailure.Unknown) }
}

/**
 * Ends the recording while the foreground service still starts. Its readiness then starts the drain, and if it never
 * comes, the audio stays for Retry.
 */
private fun ConversationDictationController.finishBeforeServiceIsReady(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (!callerAudioHasPendingOr(false)) {
        finalizeAccumulatedTranscript(sessionId, target)
        return
    }
    silenceTimeoutHandle?.cancel()
    silenceTimeoutHandle = null
    silenceDeadlineElapsedMillis = null
    cancelPendingRestart()
    state = ConversationDictationState.Starting(sessionId, target)
    val captureGeneration = captureClosureGeneration
    val closed: () -> Unit = {
        acknowledgeCaptureClosed(sessionId, captureGeneration)
        finishPlaybackInterruption(sessionId)
    }
    if (!runCatching { platform.finishCallerAudioCapture(closed) }.getOrDefault(false)) closed()
}

/** Seals a caller-owned partial chunk and starts one final provider generation to drain it. */
internal fun ConversationDictationController.sealAndDrainCallerAudio(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val captureGeneration = captureClosureGeneration
    state = ConversationDictationState.Processing(sessionId, target)
    armCallerAudioDrainTimeout(sessionId, target)
    val platformOwnsClosure =
        runCatching {
            platform.finishCallerAudioCapture {
                acknowledgeCaptureClosed(sessionId, captureGeneration)
                if (state !is ConversationDictationState.Processing || state.sessionId != sessionId) {
                    return@finishCallerAudioCapture
                }
                finishPlaybackInterruption(sessionId)
                if (platform.callerAudioHasPending()) {
                    startRecognition(sessionId, target)
                } else {
                    continueOrFinalizeCallerAudioDrain(sessionId, target)
                }
            }
        }.getOrDefault(false)
    if (!platformOwnsClosure) {
        finishPlaybackInterruption(sessionId)
        continueOrFinalizeCallerAudioDrain(sessionId, target)
    }
}

/** Keeps one drain deadline active while replacement recognizers move through their states, until audio is resolved. */
internal fun ConversationDictationController.armCallerAudioDrainTimeout(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    recognitionDeadlines.beginCallerAudioDrain(sessionId) {
        diagnosticTimeout(
            sessionId,
            currentAnswerLimitMillis(),
            "caller_audio_drain",
            isCurrent = { finishRequested && state.sessionId == sessionId },
        ) {
            expireRecognition(sessionId, target)
        }
    }
}
