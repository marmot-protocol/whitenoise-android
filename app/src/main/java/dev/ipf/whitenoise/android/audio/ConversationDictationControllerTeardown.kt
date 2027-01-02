package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS

/** Releases recognition and microphone ownership, optionally retaining the durable service lease. */
internal fun ConversationDictationController.clearRecognitionSession(
    cancel: Boolean,
    releaseDurableSession: Boolean = true,
) {
    pendingForegroundRecoverySessionId = null
    completion.dispatch.cancelBeforeTransport()
    completion.validation.reset()
    recognitionDeadlines.clearSession()
    readinessHandle?.cancel()
    readinessHandle = null
    readinessStartedAtMillis = null
    // A cancelled provider question must neither route this session nor record what it was about to learn.
    pendingProviderQuestionId = null
    foregroundLease.cancelPromotionTimeout()
    cancelPendingRestart()
    silenceTimeoutHandle?.cancel()
    silenceTimeoutHandle = null
    silenceDeadlineElapsedMillis = null
    val closingSessionId = state.sessionId
    val closingCaptureGeneration = captureClosureGeneration
    val releaseAfterCaptureClosure =
        releaseDurableSession && foregroundLease.active && foregroundMicrophoneRequired
    if (releaseAfterCaptureClosure) {
        // Dismissal can publish Idle, but the service must retain its promoted capture identity.
        foregroundLease.deferReleaseUntilCaptureClosed(closingCaptureGeneration, notificationSessionToken)
    }
    // A follow-up recording beside this session keeps its own microphone lease.
    val captureSessionId = microphone.captureSessionId.takeIf { it == closingSessionId }
    val onCaptureFinished: () -> Unit = {
        captureSessionId?.let(this::finishPlaybackInterruption)
        closingSessionId?.let { acknowledgeCaptureClosed(it, closingCaptureGeneration) }
    }
    val preserveAudio = retainedAudioFailure != null && callerAudioHasPendingOr(true)
    val platformOwnsCaptureClosure =
        runCatching {
            if (preserveAudio) {
                platform.finishCallerAudioCapture(onCaptureFinished)
            } else {
                platform.discardCallerAudio(onCaptureFinished)
            }
        }.getOrNull()
    // A disposal exception can release app audio ownership after recognizer teardown,
    // but cannot prove that a possibly separate native recorder has closed.
    val onGenerationClosed: () -> Unit =
        when (platformOwnsCaptureClosure) {
            false -> onCaptureFinished
            true -> ({})
            null -> ({ captureSessionId?.let(this::finishPlaybackInterruption) })
        }
    clearRecognitionGeneration(
        cancel = cancel,
        onAudioCaptureFinished = onGenerationClosed,
    )
    if (cancel && platformOwnsCaptureClosure == true) {
        retryDeferredRecorderClose(closingCaptureGeneration, onCaptureFinished)
    }
    if (releaseDurableSession && !releaseAfterCaptureClosure) releaseDurableSessionLease()
}

/**
 * Discard already interrupted the recorder, but native release can throw. Retry once on that capture only.
 * Neither a deadline nor an absent recorder proves closure. The original callback also stays registered.
 */
private fun ConversationDictationController.retryDeferredRecorderClose(
    generation: Long,
    onClosed: () -> Unit,
) {
    fun stillClosing(): Boolean {
        val deferred = foregroundLease.deferredReleaseCaptureGeneration
        return captureClosureGeneration == generation && deferred == generation
    }

    if (!stillClosing()) return
    captureClosureTimeoutHandle?.cancel()
    captureClosureTimeoutHandle =
        scheduleTimeout(CALLER_AUDIO_FAILURE_CLOSE_TIMEOUT_MILLIS) {
            if (stillClosing()) {
                requestForcedRecoveryCaptureClosure(
                    onClosed = { if (stillClosing()) onClosed() },
                    acknowledgeAbsentCapture = false,
                )
            }
        }
}

/** Delivery, explicit dismissal and expiry end the logical foreground lease. */
internal fun ConversationDictationController.releaseDurableSessionLease() = foregroundLease.release()

/** Ends provider-owned microphone focus without racing White Noise-owned PCM capture. */
internal fun ConversationDictationController.finishProviderOwnedCapture(sessionId: Long) {
    // White Noise-owned PCM remains paused until its recorder reports physical closure.
    val callerOwnsCapture =
        runCatching { generation.session?.usesCallerAudioCapture() ?: true }.getOrDefault(true)
    if (!callerOwnsCapture) finishPlaybackInterruption(sessionId)
}

/** Restores only playback that this recognition session interrupted, at most once. */
internal fun ConversationDictationController.finishPlaybackInterruption(sessionId: Long) {
    microphone.finish(sessionId)
    armFollowUpCapture()
}

/** Tears down one recognizer generation and optionally acknowledges physical capture closure. */
internal fun ConversationDictationController.clearRecognitionGeneration(
    cancel: Boolean,
    onAudioCaptureFinished: () -> Unit = {},
) {
    val providerEnded = generation.providerEnded
    val session = generation.retire()
    if (session == null) {
        onAudioCaptureFinished()
        return
    }
    val callerAudio = runCatching(session::usesCallerAudioCapture).getOrDefault(false)
    if (cancel) {
        runCatching { session.cancel(onAudioCaptureFinished) }
            .onFailure { onAudioCaptureFinished() }
    }
    runCatching { session.destroy(onAudioCaptureFinished) }
        .onFailure { onAudioCaptureFinished() }
    restart.noteTeardown(
        elapsedRealtime(),
        providerEndedSession = state.sessionId.takeIf { !cancel && providerEnded && callerAudio },
    )
}

/** Rejects callbacks from both superseded logical sessions and destroyed recognizer generations. */
internal fun ConversationDictationController.owns(
    sessionId: Long,
    generationId: Long,
    callback: Boolean = false,
): Boolean {
    val accepted = state.sessionId == sessionId && generation.activeId == generationId && generation.session != null
    if (!accepted && callback) {
        conversationDictationDiagnostic(
            "event=callback_rejected callback_session=$sessionId generation=$generationId reason=stale_request",
        )
    }
    return accepted
}

/** Publishes a failure after releasing recognition, retaining foreground protection for recovery data. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.fail(
    sessionId: Long,
    target: ConversationDictationTarget,
    reason: ConversationDictationFailure,
    captureEnd: DictationFailureCapture = DictationFailureCapture.Complete,
    retainedTranscript: String? = null,
    attemptRecovery: Boolean = true,
) {
    if (state.sessionId != sessionId) return
    val wasExplicitSend = explicitSendRequested
    val reachable = if (retainedTranscript.isNullOrBlank()) target else reachableTarget(sessionId, target)
    val retryReason = reason.forRecoveryTarget(changed = reachable != target)
    val failure = completedTranscriptFailure(retryReason, retainedTranscript)
    conversationDictationDiagnostic("event=session_failed failure=${failure.name}")
    val recovery =
        if (attemptRecovery) {
            recoverRecognizedDraftResult(sessionId, reachable, retainedTranscript)
        } else {
            ConversationDictationDraftRecovery.Result.Unavailable
        }
    if (state.sessionId != sessionId) return
    val blockedSendNoticePublished = publishBlockedSendNotice(sessionId, retainedTranscript, reason, wasExplicitSend)
    val recoverable = failure != ConversationDictationFailure.DeliveryUnknown && !retainedTranscript.isNullOrBlank()
    clearRecognitionSession(
        cancel = captureEnd != DictationFailureCapture.Complete,
        releaseDurableSession = !recoverable,
    )
    if (state.sessionId != sessionId) return
    val retainsAudio = retainedAudioFailure != null && callerAudioHasPendingOr(true)
    if (!retainsAudio && failure != ConversationDictationFailure.DraftWriteDeferred) {
        val mode = requestedDeliveryMode
        val explicit = completion.intent.explicit
        resetTranscriptSession()
        completion.intent.choose(mode, automatic = !explicit)
    }
    val cause =
        if (!attemptRecovery && reason == ConversationDictationFailure.Unknown) {
            ConversationDictationFailure.DraftWriteRefused
        } else {
            reason.takeIf { failure != it }
        }
    val failed =
        ConversationDictationState.Failed(
            sessionId,
            reachable,
            failure,
            retainedTranscript,
            cause = cause,
            recognitionIncomplete = captureEnd == DictationFailureCapture.CancelIncomplete,
            draftRecovered = recovery.draftRecovered,
            draftSuperseded = recovery == ConversationDictationDraftRecovery.Result.Superseded,
            blockedSendNoticePublished = blockedSendNoticePublished,
        )
    state = failed
    notificationActionGeneration += 1L
    handRecoveryToComposer(failed)
    protectFailedTranscript(retainedTranscript, failure)
}

/** Protects useful failure text after recognition cleanup and composer handoff. */
internal fun ConversationDictationController.protectFailedTranscript(
    retainedTranscript: String?,
    failure: ConversationDictationFailure,
) {
    (state as? ConversationDictationState.Failed)
        ?.takeIf { !retainedTranscript.isNullOrBlank() && failure != ConversationDictationFailure.DeliveryUnknown }
        ?.let { failed ->
            protectRetainedRecovery(failed)
            if (failed.draftSuperseded && !foregroundMicrophoneRequired && !callerAudioHasPendingOr(true)) {
                releaseDurableSessionLease()
            }
            if (foregroundMicrophoneRequired) {
                closeRecoveryCapture(failed, drainAlreadyExpired = false, captureAlreadyDiscarded = true)
            }
        }
}

/** Gives the top notice announcement ownership for an explicit Send that retained useful text. */
internal fun ConversationDictationController.publishBlockedSendNotice(
    sessionId: Long,
    transcript: String?,
    reason: ConversationDictationFailure,
    wasExplicitSend: Boolean = explicitSendRequested,
): Boolean {
    val publish = onSendBlocked ?: return false
    if (reason == ConversationDictationFailure.DeliveryUnknown ||
        !wasExplicitSend ||
        transcript.isNullOrBlank()
    ) {
        return false
    }
    val cause =
        when (reason) {
            ConversationDictationFailure.SendBlocked,
            ConversationDictationFailure.Unknown,
            ConversationDictationFailure.ProviderDisconnected,
            -> null
            else -> reason
        }
    return completion.dispatch.publishBlockedNoticeOnce(sessionId) { publish(cause) }
}

/** Send failures retain the explicit send choice while uncertain delivery keeps its separate warning. */
internal fun ConversationDictationController.completedTranscriptFailure(
    reason: ConversationDictationFailure,
    retainedTranscript: String?,
): ConversationDictationFailure =
    if (!retainedTranscript.isNullOrBlank() &&
        requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
        reason != ConversationDictationFailure.DeliveryUnknown
    ) {
        ConversationDictationFailure.SendBlocked
    } else {
        reason
    }
