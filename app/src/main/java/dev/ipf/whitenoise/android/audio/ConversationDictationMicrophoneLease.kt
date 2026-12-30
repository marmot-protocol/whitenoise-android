package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Owns the app-wide microphone lease and the playback interruption it causes.
 *
 * The lease belongs to the session that acquired it. A later session cannot reuse it while the
 * earlier recorder is still closing, and only the owning session's closure releases it, once.
 */
internal class ConversationDictationMicrophoneLease(
    private val tryAcquire: () -> Boolean,
    private val releaseMicrophone: () -> Unit,
    private val afterCapture: () -> Unit,
    private val diagnostic: (String) -> Unit,
) {
    /** Observable, so controls waiting for the previous recorder to close enable once it releases the microphone. */
    var held by mutableStateOf(false)
        private set

    /** Session whose capture currently interrupts playback, or null once it has been restored. */
    var captureSessionId: Long? = null
        private set

    private var playbackInterrupted = false

    /** The newest session that was told, with the start cue, that its microphone is listening. */
    private var cuedSessionId = 0L

    /** Stops that session's cue if it still sounds, null once it was stopped or when none was played. */
    private var stopListeningCue: (() -> Unit)? = null

    /**
     * The newest session whose microphone is known to listen: its speech service reported ready, or its waiting
     * recording started. Observable, so the tap's vibration can follow it.
     */
    var listeningSessionId by mutableStateOf(0L)
        private set

    /** The newest session whose start was felt as a vibration. */
    private var feltSessionId = 0L

    /**
     * The newest session a hold on Dictate started, or the session that resumed its request. It was felt when the hold
     * was recognized, and plays no start cue.
     */
    var heldSessionId = 0L
        private set

    /**
     * While a recognized hold's start call runs, the newest session id that existed before it, else null. A newer
     * session was made by that hold, and a recording that waited for no one opens its microphone before the call
     * returns, so before the hold could mark it.
     */
    var holdStartsAfter: Long? = null

    /**
     * The newest request that a later session resumed: the session the request was made for, then the session that
     * carries it on. Observable, so a tap's vibration can follow its request to the session that listens for it.
     */
    private var resumedRequest by mutableStateOf<Pair<Long, Long>?>(null)

    /**
     * Records that [resumedSessionId] carries on the request [failedSessionId] was made for, as an automatic recovery
     * does once Microphone access is back.
     *
     * The request keeps the session it was first made for through every such recovery, and a start already felt for
     * it, by a hold, counts as felt for the session that resumes it, which is then a hold's session too.
     */
    fun resumed(
        failedSessionId: Long,
        resumedSessionId: Long,
    ) {
        val request = resumedRequest?.takeIf { it.second == failedSessionId }?.first ?: failedSessionId
        resumedRequest = request to resumedSessionId
        if (feltSessionId >= failedSessionId) feltSessionId = maxOf(feltSessionId, resumedSessionId)
        if (heldSessionId == failedSessionId) heldSessionId = resumedSessionId
    }

    /** Records that a hold on Dictate started [sessionId], before it listens. An older session never replaces it. */
    fun held(sessionId: Long) {
        if (sessionId > heldSessionId) heldSessionId = sessionId
    }

    /** The session that now carries the request first made for [sessionId], that session itself if none resumed it. */
    fun carrying(sessionId: Long?): Long? = resumedRequest?.takeIf { it.first == sessionId }?.second ?: sessionId

    /**
     * Claims the one start cue of [sessionId], false when it or a later session already had one.
     *
     * Session ids only grow, so a session that re-enters listening after a speech service restart, or after a later
     * recording was announced, never claims a second cue.
     */
    fun claimListeningCue(sessionId: Long): Boolean {
        if (sessionId <= cuedSessionId) return false
        cuedSessionId = sessionId
        return true
    }

    /** Keeps the way to [stop] the cue just started for the claimed session, so [finish] can end it. */
    fun listeningCueStarted(stop: (() -> Unit)?) {
        stopListeningCue = stop
    }

    /** Records that the microphone of [sessionId] listens. An older session never replaces a newer one. */
    fun listening(sessionId: Long) {
        if (sessionId > listeningSessionId) listeningSessionId = sessionId
    }

    /**
     * Claims the one start vibration of [sessionId], false when it or a later session already had one.
     *
     * A hold is felt when it is recognized and a tap when its microphone opens, and both ask here, so no start is
     * felt twice.
     */
    fun claimStartHaptic(sessionId: Long): Boolean {
        if (sessionId <= feltSessionId) return false
        feltSessionId = sessionId
        return true
    }

    /** Whether a replaced session's recorder still holds the lease. */
    fun heldByOtherSession(sessionId: Long): Boolean = held && captureSessionId != sessionId

    fun acquire(sessionId: Long): Boolean {
        val acquired = tryAcquire()
        diagnostic("event=microphone_lease acquired=$acquired")
        if (!acquired) return false
        held = true
        captureSessionId = sessionId
        playbackInterrupted = true
        return true
    }

    /** Stops the cue of [sessionId] if it still sounds, so it never sounds on after its capture gave way. */
    private fun endListeningCue(sessionId: Long) {
        if (sessionId != cuedSessionId) return
        val stop = stopListeningCue ?: return
        stopListeningCue = null
        runCatching(stop)
    }

    /** Restores only playback that [sessionId] interrupted and releases its microphone, at most once. */
    fun finish(sessionId: Long) {
        endListeningCue(sessionId)
        if (!playbackInterrupted || captureSessionId != sessionId) return
        playbackInterrupted = false
        captureSessionId = null
        if (held) {
            held = false
            diagnostic("event=microphone_lease_released")
            runCatching(releaseMicrophone)
        }
        runCatching(afterCapture)
    }
}
