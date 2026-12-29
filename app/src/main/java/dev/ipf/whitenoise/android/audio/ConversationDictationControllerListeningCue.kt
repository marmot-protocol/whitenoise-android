package dev.ipf.whitenoise.android.audio

/**
 * Moves a dictation from starting to listening, and says so with the start cue when White Noise itself records.
 *
 * A speech service that opens the microphone for itself gets no cue from the app: the app cannot keep the sound
 * out of that service's audio, where it could come back as text, and a service with a start sound of its own
 * plays it there. A request that only finishes audio already recorded opens no microphone and gets none either.
 */
internal fun ConversationDictationController.enterListening(
    sessionId: Long,
    target: ConversationDictationTarget,
    readyAtElapsedMillis: Long,
) {
    state =
        ConversationDictationState.Listening(
            sessionId = sessionId,
            target = target,
            startedAtElapsedMillis = readyAtElapsedMillis,
        )
    val recordsForItself = runCatching { generation.session?.usesCallerAudioCapture() }.getOrNull() == true
    playListeningCue(sessionId, appOwnsCapture = recordsForItself && !finishRequested)
}

/**
 * Plays the start cue once per dictation session, for a microphone White Noise opened itself.
 *
 * A session keeps its id through every restart of the speech service, and a recording that waited keeps it when
 * its turn comes, so only the first call of a session can sound. A cue that cannot be played changes nothing else.
 */
internal fun ConversationDictationController.playListeningCue(
    sessionId: Long,
    appOwnsCapture: Boolean,
) {
    if (!microphone.claimListeningCue(sessionId)) return
    val played = appOwnsCapture && runCatching { platform.playListeningCue() }.getOrDefault(false)
    conversationDictationDiagnostic("event=listening_cue played=$played app_capture=$appOwnsCapture")
}
