package dev.ipf.whitenoise.android.audio.tts

import android.media.session.MediaSession
import kotlinx.coroutines.flow.StateFlow

/**
 * What the playback service needs from the app: the controller it mirrors and
 * the sentence/message-level system transport it forwards. An interface so service behavior is
 * testable with a real [TtsController] and no application singleton.
 */
internal interface TtsPlaybackSessionHost {
    val controller: TtsController

    /** Backing conversation source when the active session can page conversation history, else null. */
    val conversationSource: StateFlow<TtsConversationSource?>? get() = null

    /** Advances the system-media cursor by one logical sentence. */
    fun nextSentence()

    /** Moves the system-media cursor to the previous logical sentence. */
    fun previousSentence()

    /** Advances the system-media cursor by one message, paging history when needed. */
    fun nextMessage() = Unit

    /** Moves the system-media cursor to the previous message, paging history when needed. */
    fun previousMessage() = Unit

    /**
     * Whether message-level jumps (fast-forward/rewind) are supported for the current session.
     * Single-attachment playback suppresses them so fast-forward cannot terminate playback.
     */
    fun supportsMessageNavigation(): Boolean =
        messageNavigationSupported(
            state = controller.state.value,
            source = conversationSource?.value,
        )

    /** Ends playback and clears the shared history session. */
    fun stopSession()

    /** Ends playback because the reader pressed Stop; automatic cleanup uses [stopSession]. */
    fun stopSessionByReader() = stopSession()

    /**
     * Re-evaluates App Lock against monotonic elapsedRealtime() and stops playback when expired.
     * Returns true while App Lock permits background playback actions.
     */
    fun enforceAppLockBoundary(): Boolean = true
}

/** Shared predicate keeping MediaSession advertised actions and callback gating in step. */
internal fun messageNavigationSupported(
    state: TtsState,
    source: TtsConversationSource?,
): Boolean = (source != null && source.sessionId == state.sessionId) || state.messageCount > 1

/** Platform transport callback that forwards every action to the shared app session. */
internal class TtsPlaybackMediaSessionCallback(
    private val host: TtsPlaybackSessionHost,
    private val isDeviceLocked: () -> Boolean = { false },
) : MediaSession.Callback() {
    private val controller = host.controller

    /** The playback session this callback operates, fixed when it is created. */
    internal val sessionId = controller.state.value.sessionId

    /** Platform callbacks may arrive after a new queue has replaced their session. */
    private fun ownsSession(): Boolean =
        host.controller === controller &&
            controller.state.value.sessionId == sessionId &&
            TtsPlaybackSessionModel.from(controller.state.value).isActive

    /** Validate and operate under the controller's queue-replacement lock. */
    private inline fun withOwnedSession(action: () -> Unit) {
        synchronized(controller) {
            if (ownsSession()) action()
        }
    }

    /** Re-evaluates monotonic App Lock expiry first (stopping if expired), then checks device lock. */
    private fun canControlPlayback(): Boolean = host.enforceAppLockBoundary() && !isDeviceLocked()

    /** Resumes the paused controller without rebuilding its queue. */
    override fun onPlay() {
        withOwnedSession { if (canControlPlayback()) controller.resume() }
    }

    /** Pauses the shared controller while retaining its sentence cursor. */
    override fun onPause() {
        withOwnedSession { controller.pause() }
    }

    /** Ends both platform playback and the app-owned history session. */
    override fun onStop() {
        withOwnedSession { host.stopSessionByReader() }
    }

    /** Advances one logical sentence, paging history at a message edge when needed. */
    override fun onSkipToNext() {
        withOwnedSession { if (canControlPlayback()) host.nextSentence() }
    }

    /** Moves back one logical sentence, paging history at a message edge when needed. */
    override fun onSkipToPrevious() {
        withOwnedSession { if (canControlPlayback()) host.previousSentence() }
    }

    /** Advances one message when message navigation is supported, paging history at a message edge. */
    override fun onFastForward() {
        withOwnedSession { if (canControlPlayback() && host.supportsMessageNavigation()) host.nextMessage() }
    }

    /** Moves back one message when message navigation is supported, paging history at a message edge. */
    override fun onRewind() {
        withOwnedSession { if (canControlPlayback() && host.supportsMessageNavigation()) host.previousMessage() }
    }
}
