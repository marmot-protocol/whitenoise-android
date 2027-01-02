package dev.ipf.whitenoise.android.audio

/**
 * Moves a dictation from starting to listening and signals that the microphone is ready.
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
    // A synchronous ready callback can arrive before session.start() returns to the controller.
    val callerAudioCapture =
        generation.callerAudioEndpointingActive || generation.session?.usesCallerAudioCapture() == true
    playListeningCue(
        sessionId,
        callerAudioCapture = callerAudioCapture,
        microphoneOpened = !finishRequested,
        listeningAtElapsedMillis = readyAtElapsedMillis,
    )
}

/**
 * Signals microphone readiness once per dictation session.
 *
 * [listeningAtElapsedMillis] is when the provider reported readiness. The cue's start deadline counts from it.
 *
 * A session keeps its id through every restart of the speech service, and a recording that waited keeps it when
 * its turn comes, so only the first call of a session can sound. The cue is stopped when that session gives the
 * microphone back. A cue that cannot be played changes nothing else. The same moment is what a tap's vibration
 * waits for.
 *
 * The audible cue is reserved for taps whose speech service opens the microphone. A hold already gave feedback
 * when recognized, and app-owned recordings keep the start of speech free of a cue.
 */
internal fun ConversationDictationController.playListeningCue(
    sessionId: Long,
    callerAudioCapture: Boolean,
    microphoneOpened: Boolean = true,
    listeningAtElapsedMillis: Long = elapsedRealtime(),
) {
    if (!microphone.claimListeningCue(sessionId)) return
    if (microphoneOpened) microphone.listening(sessionId)
    val held = startedByHold(sessionId)
    val timely = elapsedRealtime() - listeningAtElapsedMillis <= AndroidMicrophoneStartCue.START_BOUND_MILLIS
    val providerOwnsMicrophone = microphoneOpened && !callerAudioCapture
    val stop =
        if (providerOwnsMicrophone && !held && timely) {
            runCatching { platform.playListeningCue(listeningAtElapsedMillis) }.getOrNull()
        } else {
            null
        }
    microphone.listeningCueStarted(stop)
    conversationDictationDiagnostic(
        "event=listening_cue played=${stop != null} microphone_opened=$microphoneOpened held=$held",
    )
}

/** Whether a hold on Dictate started [sessionId], also one whose start call is still running. */
private fun ConversationDictationController.startedByHold(sessionId: Long): Boolean {
    val startingAfter = microphone.holdStartsAfter
    if (startingAfter != null && sessionId > startingAfter) microphone.held(sessionId)
    return sessionId == microphone.heldSessionId
}
