package dev.ipf.whitenoise.android.audio

/**
 * Takes the kept report that the recorder of [sessionId] ended by itself, so that the next request recognizes its
 * audio instead of failing. The message can lack its last words, so a Send keeps its text for review.
 */
internal fun ConversationDictationController.takeCaptureEnd(sessionId: Long): ConversationDictationCallerAudioFailure? {
    val failure = runCatching(platform::acknowledgeRetainedCallerAudioFailure).getOrNull()
    if (failure != null) followUp.blockedSendSessionId = sessionId
    return failure
}

/**
 * Settles the live promoted recording [sessionId] if its recorder ended between two requests. Silenced recordings
 * show the microphone warning and keep their audio for Retry. Other ended recordings drain into the draft.
 */
internal fun ConversationDictationController.finishRetainedCutShort(sessionId: Long): Boolean {
    if (finishRequested || followUp.promotedRecordingSessionId != sessionId) return false
    val target = state.target?.takeIf { state.sessionId == sessionId } ?: return false
    val failure = takeCaptureEnd(sessionId) ?: return false
    if (failure != ConversationDictationCallerAudioFailure.Silenced) return goOnWithoutRecorder(sessionId)
    failOrRetainTranscript(sessionId, target, failure.recognitionFailure)
    return true
}

/**
 * Goes on with the audio of [sessionId] after its recorder ended by itself. A finished recording needs no recorder any
 * more, and a promoted one finishes here like one that ended while it still waited. Returns false for a recording that
 * the person still speaks into, because only a visible stop tells them that nobody listens.
 */
internal fun ConversationDictationController.goOnWithoutRecorder(sessionId: Long): Boolean {
    if (!finishRequested && followUp.promotedRecordingSessionId != sessionId) return false
    followUp.blockedSendSessionId = sessionId
    conversationDictationDiagnostic("event=recorder_ended action=drain finishing=$finishRequested")
    if (!finishRequested) stopWithDeliveryMode(ConversationDictationDeliveryMode.PasteIntoDraft, automatic = true)
    return true
}
