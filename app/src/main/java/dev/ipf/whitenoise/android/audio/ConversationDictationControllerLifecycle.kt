package dev.ipf.whitenoise.android.audio

/** Only native closure acknowledgment may narrow microphone ownership and disarm its watchdog. */
internal fun ConversationDictationController.acknowledgeCaptureClosed(
    sessionId: Long,
    captureGeneration: Long,
) {
    if (captureGeneration != captureClosureGeneration) return
    val releasesTerminalLease = foregroundLease.deferredReleaseCaptureGeneration == captureGeneration
    if (state.sessionId != sessionId && !releasesTerminalLease) return
    finishTiming.captureClosed(elapsedRealtime())
    foregroundMicrophoneRequired = false
    captureClosureTimeoutHandle?.cancel()
    captureClosureTimeoutHandle = null
    // A dictation that waited for this recorder to close takes its service over, otherwise the service ends.
    if (!keepLeaseForNextInSlot(captureGeneration)) foregroundLease.releaseAfterCaptureClosed(captureGeneration)
    val failed = state as? ConversationDictationState.Failed
    val recoveryPresented =
        failed?.let { pendingForegroundRecoverySessionId == sessionId || it.draftSuperseded } == true
    if (recoveryPresented && !hasUnrecoveredTranscript && !callerAudioHasPendingOr(true)) {
        releaseDurableSessionLease()
    }
    if (recoveryHandedToComposer) (state as? ConversationDictationState.Failed)?.let(this::handRecoveryToComposer)
    releaseExpiredRecoveryProtection()
    reattachForegroundRecoveryAfterClosure()
    armFollowUpCapture()
    takeSlotAfterCaptureClosed()
}

/** Retries only the captured deferred draft; competing edits remain intact. */
internal fun ConversationDictationController.retryForegroundDeferredDraft(failed: ConversationDictationState.Failed) {
    val transcript = failed.retainedTranscript ?: return
    val result =
        completion.retryDeferred(failed.sessionId, failed.target) {
            completedTargetValidation(failed.target, includeReply = false)
        }
    when (result) {
        ConversationDictationCompletionOwner.PasteResult.Accepted -> complete(failed.target)
        ConversationDictationCompletionOwner.PasteResult.Retained ->
            fail(
                failed.sessionId,
                failed.target,
                ConversationDictationFailure.Unknown,
                retainedTranscript = transcript,
                attemptRecovery = false,
            )
        ConversationDictationCompletionOwner.PasteResult.Superseded ->
            state =
                failed.copy(
                    reason = ConversationDictationFailure.Unknown,
                    cause = ConversationDictationFailure.DraftWriteRefused,
                    draftSuperseded = true,
                )
        ConversationDictationCompletionOwner.PasteResult.DeferredByHost,
        ConversationDictationCompletionOwner.PasteResult.Abandoned,
        -> Unit
    }
}

/** A foreground return cannot substitute for native recorder closure or disarm its watchdog. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.reattachForegroundRecoveryAfterClosure() {
    expireRetainedRecoveryIfDue()
    val failed = state as? ConversationDictationState.Failed ?: return
    if (recoveryProtectionExpired) return
    val hasRecoveryData = hasUnrecoveredTranscript || callerAudioHasPendingOr(false)
    if (failed.reason == ConversationDictationFailure.DeliveryUnknown || !hasRecoveryData) {
        pendingForegroundRecoverySessionId = null
        return
    }
    if (pendingForegroundRecoverySessionId != failed.sessionId ||
        foregroundLease.active ||
        foregroundMicrophoneRequired
    ) {
        return
    }
    pendingForegroundRecoverySessionId = null
    ensureDurableSession(failed.sessionId, failed.target)
}

/** A sealed-audio retry needs its provider, but never requests or reacquires microphone capture. */
internal fun ConversationDictationController.acknowledgeSealedAudioReady(
    current: ConversationDictationState.Starting,
    sessionToken: String,
) {
    val available = platform.recognitionAvailable()
    val continues = canContinueInto(current.target)
    if (!ownsDurableSession(current.sessionId, sessionToken)) return
    when {
        !continues -> endWithoutTarget(current.sessionId, current.target)
        available -> acknowledgeDurableServiceReady(current.sessionId, current.target)
        else ->
            failWithRetainedCallerAudio(
                current.sessionId,
                current.target,
                ConversationDictationFailure.ProviderUnavailable,
            )
    }
}

/** The chat went away before the service was ready. Speech that was already recorded stays for Retry. */
internal fun ConversationDictationController.endUnavailableStart(
    sessionId: Long,
    sessionToken: String,
) {
    if (ownsDurableSession(sessionId, sessionToken)) abortSessionPreservingTranscript("target_unavailable")
}

internal fun ConversationDictationController.acknowledgeDurableServiceReady(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    foregroundLease.markReady()
    if (!finishRequested || !restart.pending) startRecognition(sessionId, target)
}

internal fun ConversationDictationController.ownsDurableSession(
    sessionId: Long,
    sessionToken: String,
): Boolean =
    foregroundLease.active &&
        state.sessionId == sessionId &&
        notificationSessionToken == sessionToken

/**
 * Measures the interval from the first accepted Paste or Send until the transcript is ready.
 *
 * Holds durations and counts only, never transcript text. Main-thread confined like the controller.
 */
internal class ConversationDictationFinishTiming {
    private var tapAt: Long? = null
    private var captureClosedAt: Long? = null
    private var lastResultAt: Long? = null
    private var generations = 0L
    private var retries = 0L
    private var settleWaitMillis = 0L
    private var lastResultSample: Long? = null
    private var secondHearingSince: Long? = null
    private var secondHearingMillis = 0L

    /** False once second hearings have used up the time they may add between the tap and the transcript. */
    val allowsSecondHearing: Boolean get() = secondHearingMillis < SECOND_HEARING_BUDGET_MILLIS

    /** Keeps the first accepted completion action; a later replacement choice does not restart the clock. */
    fun tap(now: Long) {
        if (tapAt == null) tapAt = now
    }

    /** Records when capture closed, once per timed tap. */
    fun captureClosed(now: Long) {
        if (tapAt != null && captureClosedAt == null) captureClosedAt = now
    }

    /** Records an accepted result; [lastSampleExclusive] is the end of its caller-audio chunk, if any. */
    fun result(
        now: Long,
        lastSampleExclusive: Long?,
    ) {
        if (lastSampleExclusive != null) lastResultSample = maxOf(lastResultSample ?: 0L, lastSampleExclusive)
        if (tapAt != null) lastResultAt = now
    }

    /**
     * Counts a recognition generation for the timed tap. Everything from the start of a generation that hears audio
     * again to the start of the next one is time spent in second hearings, as far as it lies after the tap.
     */
    fun generationStarted(
        now: Long,
        hearsAgain: Boolean,
    ) {
        tapAt?.let { tap ->
            generations += 1
            secondHearingSince?.let { secondHearingMillis += now - maxOf(it, tap) }
        }
        secondHearingSince = now.takeIf { hearsAgain }
    }

    /** Counts a retry for the timed tap. */
    fun retryScheduled() {
        if (tapAt != null) retries += 1
    }

    /** Adds [delayMillis] to the timed tap's settle wait. */
    fun settleWait(delayMillis: Long) {
        if (tapAt != null) settleWaitMillis += delayMillis
    }

    /** Returns the content-free diagnostic once per tap, or null when no completion action was timed. */
    fun transcriptReady(
        now: Long,
        mode: ConversationDictationDeliveryMode,
    ): String? {
        val tap = tapAt ?: return null
        val action = if (mode == ConversationDictationDeliveryMode.SendOnFinish) "send" else "paste"
        val line =
            buildString {
                append("event=finish_timing action=").append(action)
                captureClosedAt?.let { append(" tap_to_capture_closed_ms=").append(it - tap) }
                lastResultAt?.let { append(" tap_to_last_result_ms=").append(it - tap) }
                append(" tap_to_transcript_ready_ms=").append(now - tap)
                append(" generations_after_tap=").append(generations)
                append(" retries_after_tap=").append(retries)
                append(" settle_wait_ms=").append(settleWaitMillis)
                lastResultSample?.let {
                    append(" audio_ms=").append(it * MILLIS_PER_SECOND / CALLER_AUDIO_SAMPLE_RATE_HZ)
                }
            }
        reset()
        return line
    }

    /** Clears the timing for the next tap. */
    fun reset() {
        tapAt = null
        captureClosedAt = null
        lastResultAt = null
        generations = 0L
        retries = 0L
        settleWaitMillis = 0L
        lastResultSample = null
        secondHearingSince = null
        secondHearingMillis = 0L
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val SECOND_HEARING_BUDGET_MILLIS = 300_000L
    }
}
