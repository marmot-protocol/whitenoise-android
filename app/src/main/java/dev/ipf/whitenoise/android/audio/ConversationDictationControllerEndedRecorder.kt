package dev.ipf.whitenoise.android.audio

/**
 * Takes the kept report that the recorder of [sessionId] ended by itself, so that the next request recognizes its
 * audio instead of failing. The message can lack its last words, so a Send keeps its text for review.
 */
internal fun ConversationDictationController.takeEndedRecorder(sessionId: Long): Boolean {
    val ended = runCatching(platform::acknowledgeRetainedCallerAudioFailure).getOrDefault(false)
    if (ended) followUp.blockedSendSessionId = sessionId
    return ended
}

/**
 * Finishes the live promoted recording [sessionId] if its recorder ended by itself between two requests, where no
 * stream can report that. The next request would ask for the microphone again, and a refusal would cost the audio.
 */
internal fun ConversationDictationController.finishRetainedCutShort(sessionId: Long): Boolean =
    !finishRequested &&
        followUp.promotedRecordingSessionId == sessionId &&
        takeEndedRecorder(sessionId) &&
        goOnWithoutRecorder(sessionId)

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
