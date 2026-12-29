package dev.ipf.whitenoise.android.audio

/**
 * Shows the owned generation as listening and says so with the start cue.
 *
 * A dictation restarts its speech service many times, and each restart comes back through here, so the cue is
 * claimed once per logical session. A start that fails or is cancelled never reaches this point.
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
    playListeningCue(sessionId, afterProvider = true)
}

/**
 * Plays the start cue for [sessionId] unless that session already had it.
 *
 * [afterProvider] is false for a recording that waits beside an earlier dictation: no speech service started for
 * it, so there is no start sound of a service to give way to.
 */
internal fun ConversationDictationController.playListeningCue(
    sessionId: Long,
    afterProvider: Boolean,
) {
    if (!microphone.claimListeningCue(sessionId)) return
    val played = runCatching { platform.playListeningCue(afterProvider) }.getOrDefault(false)
    conversationDictationDiagnostic("event=listening_cue played=$played after_provider=$afterProvider")
}
