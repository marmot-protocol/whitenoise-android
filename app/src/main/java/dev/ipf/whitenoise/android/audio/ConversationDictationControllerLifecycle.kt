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
    foregroundLease.releaseAfterCaptureClosed(captureGeneration)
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
}

/** Retries only the captured deferred draft; competing edits remain intact. */
internal fun ConversationDictationController.retryForegroundDeferredDraft(failed: ConversationDictationState.Failed) {
    val transcript = failed.retainedTranscript ?: return
    when (completion.retryDeferred(failed.sessionId, failed.target)) {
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
    if (!ownsDurableSession(current.sessionId, sessionToken)) return
    if (available) {
        acknowledgeDurableServiceReady(current.sessionId, current.target)
    } else {
        failWithRetainedCallerAudio(
            current.sessionId,
            current.target,
            ConversationDictationFailure.ProviderUnavailable,
        )
    }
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

/** What a conversation's dictation is doing, as shown outside the conversation. */
internal enum class ConversationDictationActivity {
    Listening,
    Transcribing,
}

/** Passive chat-list status: whether this conversation is capturing speech or turning it into text. */
internal fun ConversationDictationController.chatListActivity(
    accountRef: String,
    groupIdHex: String,
): ConversationDictationActivity? =
    if (!isOwnedBy(accountRef, groupIdHex)) {
        null
    } else {
        when (state) {
            is ConversationDictationState.Starting,
            is ConversationDictationState.Listening,
            is ConversationDictationState.Processing,
            ->
                when {
                    captureInProgress -> ConversationDictationActivity.Listening
                    deliveryInProgress -> null
                    else -> ConversationDictationActivity.Transcribing
                }
            is ConversationDictationState.ProviderActivityActive -> ConversationDictationActivity.Listening
            else -> null
        }
    }

/** Measures the interval from the first accepted Paste or Send until the transcript is ready. */
internal class ConversationDictationFinishTiming {
    private var tapAt: Long? = null
    private var captureClosedAt: Long? = null
    private var lastResultAt: Long? = null
    private var generations = 0L
    private var retries = 0L
    private var settleWaitMillis = 0L
    private var lastResultSample: Long? = null

    fun tap(now: Long) {
        if (tapAt == null) tapAt = now
    }

    fun captureClosed(now: Long) {
        if (tapAt != null && captureClosedAt == null) captureClosedAt = now
    }

    fun result(
        now: Long,
        lastSampleExclusive: Long?,
    ) {
        if (lastSampleExclusive != null) lastResultSample = maxOf(lastResultSample ?: 0L, lastSampleExclusive)
        if (tapAt != null) lastResultAt = now
    }

    fun generationStarted() {
        if (tapAt != null) generations += 1
    }

    fun retryScheduled() {
        if (tapAt != null) retries += 1
    }

    fun settleWait(delayMillis: Long) {
        if (tapAt != null) settleWaitMillis += delayMillis
    }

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

    fun reset() {
        tapAt = null
        captureClosedAt = null
        lastResultAt = null
        generations = 0L
        retries = 0L
        settleWaitMillis = 0L
        lastResultSample = null
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
