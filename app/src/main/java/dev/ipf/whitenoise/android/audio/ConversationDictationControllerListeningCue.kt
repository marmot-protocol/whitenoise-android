package dev.ipf.whitenoise.android.audio

/**
 * Moves a dictation from starting to listening, and says so with the start cue.
 *
 * The cue plays whoever opened the microphone, White Noise or the speech service. A request that only finishes
 * audio already recorded opens no microphone and gets none, and neither does a dictation a hold started.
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
    val openedAt =
        generation.callerAudioStartedAtMillis ?: generation.session?.recorderStartedAtMillis ?: readyAtElapsedMillis
    playListeningCue(sessionId, microphoneOpened = !finishRequested, listeningAtElapsedMillis = openedAt)
}

/**
 * Plays the start cue once per dictation session, when its microphone has opened.
 *
 * [listeningAtElapsedMillis] is when the microphone opened. The cue's start deadline counts from it.
 *
 * A session keeps its id through every restart of the speech service, and a recording that waited keeps it when
 * its turn comes, so only the first call of a session can sound. The cue is stopped when that session gives the
 * microphone back. A cue that cannot be played changes nothing else. The same moment is what a tap's vibration
 * waits for.
 *
 * A dictation that a hold started plays no cue. The hold was felt when it was recognized, often before the speech
 * service is ready, so its person may already be speaking, and the cue's mute stretch would silence those words.
 * Without a cue that stretch is never opened, and the session still counts as listening.
 */
internal fun ConversationDictationController.playListeningCue(
    sessionId: Long,
    microphoneOpened: Boolean = true,
    listeningAtElapsedMillis: Long = elapsedRealtime(),
) {
    if (!microphone.claimListeningCue(sessionId)) return
    if (microphoneOpened) microphone.listening(sessionId)
    val held = startedByHold(sessionId)
    val timely = elapsedRealtime() - listeningAtElapsedMillis <= AndroidMicrophoneStartCue.START_BOUND_MILLIS
    val stop =
        if (microphoneOpened && !held && timely) {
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
