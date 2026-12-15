package dev.ipf.whitenoise.android.audio

/** Recognition timers share one policy; session and generation identity remain with their owners. */
internal class ConversationDictationRecognitionDeadlines {
    enum class GenerationPhase(
        val diagnosticName: String,
    ) {
        Startup("recognizer_start"),
        Processing("processing"),
    }

    private var sessionTimeout: ConversationDictationTimeoutHandle? = null
    private var generationTimeout: ConversationDictationTimeoutHandle? = null
    private var generationPhase: GenerationPhase? = null
    private var drainingSessionId: Long? = null

    /** Reports whether this session owns the active caller-audio drain deadline. */
    fun isDraining(sessionId: Long): Boolean = drainingSessionId == sessionId

    /** Replaces the session bound and clears any previous caller-audio drain policy. */
    fun armSession(create: () -> ConversationDictationTimeoutHandle) {
        clearSession()
        sessionTimeout = create()
    }

    /** One bounded attempt covers every queued chunk and replacement recognizer. */
    fun beginCallerAudioDrain(
        sessionId: Long,
        create: () -> ConversationDictationTimeoutHandle,
    ) {
        if (drainingSessionId == sessionId) return
        clearSession()
        drainingSessionId = sessionId
        if (generationPhase == GenerationPhase.Processing) cancelGeneration()
        sessionTimeout = create()
    }

    /** Completed audio hands off to the completion owner's separate validation and dispatch bounds. */
    fun finishCallerAudioDrain(sessionId: Long) {
        if (isDraining(sessionId)) clearSession()
    }

    /** Replaces the provider bound unless this session already owns a processing drain deadline. */
    fun armGeneration(
        sessionId: Long,
        phase: GenerationPhase,
        create: () -> ConversationDictationTimeoutHandle,
    ) {
        // A suppressed processing timer also leaves any outstanding startup bound intact.
        if (drainingSessionId == sessionId && phase == GenerationPhase.Processing) return
        cancelGeneration()
        generationPhase = phase
        generationTimeout = create()
    }

    /** Readiness and generation retirement release only that provider's timer. */
    fun cancelGeneration() {
        generationTimeout?.cancel()
        generationTimeout = null
        generationPhase = null
    }

    /** Cancels the session or drain bound and ends processing-timer suppression. */
    fun clearSession() {
        sessionTimeout?.cancel()
        sessionTimeout = null
        drainingSessionId = null
    }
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

/** Handles involuntary teardown without routing already recognized text through cancellation. */
internal fun ConversationDictationController.abortSessionPreservingTranscript(reason: String) {
    conversationDictationDiagnostic(
        "event=session_abort reason=$reason accepted=${!deliveryInProgress} " +
            "has_text=${accumulatedTranscript.isNotBlank() || completion.transcript.isNotBlank()}",
    )
    if (deliveryInProgress) {
        conversationDictationDiagnostic("event=session_abort accepted=false reason=delivery_in_progress")
        return
    }
    val current = state
    val sessionId = current.sessionId
    val target = current.target
    val transcript = accumulatedTranscript.trim().ifBlank { completion.transcript.trim() }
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
    } else if (sessionId != null &&
        target != null &&
        unresolvedRecognitionFailure == ConversationDictationFailure.Interrupted
    ) {
        fail(
            sessionId,
            target,
            ConversationDictationFailure.Interrupted,
            captureEnd = DictationFailureCapture.CancelIncomplete,
        )
    } else {
        cancelSession()
    }
}

internal fun ConversationDictationController.interruptedTranscriptFailure(): ConversationDictationFailure? {
    val incomplete =
        generation.session != null ||
            unresolvedRecognitionFailure != null ||
            runCatching(platform::callerAudioHasPending).getOrDefault(true)
    return if (incomplete) unresolvedRecognitionFailure ?: ConversationDictationFailure.Unknown else null
}
