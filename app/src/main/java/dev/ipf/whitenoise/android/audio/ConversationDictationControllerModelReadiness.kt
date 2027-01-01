package dev.ipf.whitenoise.android.audio

/**
 * Safety bound for a platform that never answers. It outlives the platform's own readiness timeout, so a real
 * answer, including its unknown one, always wins.
 */
internal const val MODEL_READINESS_SAFETY_TIMEOUT_MILLIS = 3_000L

/**
 * Asks the provider about its speech model before the microphone opens, then records or explains what is missing.
 *
 * Without an answer the recording starts, because the request's own errors still explain a real problem. A platform
 * that answers inline never shows [ConversationDictationState.CheckingProvider].
 */
internal fun ConversationDictationController.startWhenModelReady(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val questionId = ++nextProviderQuestionId
    pendingProviderQuestionId = questionId
    val handle =
        runCatching {
            platform.checkSpeechModel { readiness -> resolveSpeechModel(questionId, sessionId, target, readiness) }
        }.getOrElse { failure ->
            if (failure !is RuntimeException) throw failure
            resolveSpeechModel(questionId, sessionId, target, OfflineSpeechModelReadiness.Unknown)
            ConversationDictationTimeoutHandle {}
        }
    if (pendingProviderQuestionId != questionId) return
    beginProviderCheck(sessionId, target)
    armSessionTimeout(sessionId, MODEL_READINESS_SAFETY_TIMEOUT_MILLIS, "model_readiness") {
        resolveSpeechModel(questionId, sessionId, target, OfflineSpeechModelReadiness.Unknown)
    }
    readinessHandle = handle
}

/** Applies the first answer to this exact question while its session is still the current one. */
private fun ConversationDictationController.resolveSpeechModel(
    questionId: Long,
    sessionId: Long,
    target: ConversationDictationTarget,
    readiness: OfflineSpeechModelReadiness,
) {
    if (pendingProviderQuestionId != questionId || state.sessionId != sessionId) return
    if (abortUnavailableFreshReplyRetry(sessionId, target)) return
    pendingProviderQuestionId = null
    val waited = state is ConversationDictationState.CheckingProvider
    if (waited) {
        recognitionDeadlines.clearSession()
        readinessHandle?.cancel()
        readinessHandle = null
    }
    conversationDictationDiagnostic("event=model_readiness result=${readiness.name}")
    val failure = readiness.dictationFailure
    if (failure != null) {
        if (waited) emitReadiness(ConversationDictationReadinessPhase.ProviderUnavailable)
        fail(sessionId, target, failure)
        return
    }
    if (waited) emitReadiness(ConversationDictationReadinessPhase.ServiceReady)
    state = ConversationDictationState.Starting(sessionId, target)
    startRecognition(sessionId, target)
}
