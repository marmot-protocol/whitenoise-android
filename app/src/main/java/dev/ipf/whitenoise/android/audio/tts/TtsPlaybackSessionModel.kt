package dev.ipf.whitenoise.android.audio.tts

import android.media.session.PlaybackState

/**
 * What the background playback surface (foreground-service notification and
 * MediaSession) shows for one controller state. Pure mapping so the
 * notification/session contract is unit-testable without Android.
 *
 * Metadata is deliberately generic: the lock screen and notification shade
 * never see sender names, chat titles, message text, or decrypted previews —
 * only that White Noise is reading messages.
 */
internal data class TtsPlaybackSessionModel(
    val isActive: Boolean,
    val isPlaying: Boolean,
    val navigationEnabled: Boolean,
    val isPreparing: Boolean = false,
    val messageNavigationEnabled: Boolean = false,
    val playbackSpeed: Float = if (isPlaying) 1f else 0f,
) {
    companion object {
        fun from(
            state: TtsState,
            messageNavigationEnabled: Boolean = false,
            playbackSpeed: Float = 1f,
        ): TtsPlaybackSessionModel =
            when (state) {
                is TtsState.Preparing ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = false,
                        navigationEnabled = state.chunkCount > 0,
                        isPreparing = true,
                        messageNavigationEnabled = false,
                        playbackSpeed = 0f,
                    )

                is TtsState.Speaking ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = true,
                        navigationEnabled = true,
                        messageNavigationEnabled = messageNavigationEnabled,
                        playbackSpeed = playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f,
                    )

                is TtsState.Paused ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = false,
                        navigationEnabled = true,
                        messageNavigationEnabled = messageNavigationEnabled,
                        playbackSpeed = 0f,
                    )

                // Idle and Error both mean nothing can play: the queue is
                // already cleared, so a lingering service would hold a stale
                // notification and an idle foreground lease.
                is TtsState.Idle, is TtsState.Error ->
                    TtsPlaybackSessionModel(
                        isActive = false,
                        isPlaying = false,
                        navigationEnabled = false,
                        messageNavigationEnabled = false,
                        playbackSpeed = 0f,
                    )
            }
    }

    /** Maps this transport model into a platform [PlaybackState] with live applied speed and gated jump actions. */
    fun toPlatformPlaybackState(): PlaybackState {
        val baseActions =
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
        val actions =
            when {
                isPreparing -> PlaybackState.ACTION_STOP
                messageNavigationEnabled ->
                    baseActions or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
                else -> baseActions
            }
        val stateCode =
            when {
                isPreparing -> PlaybackState.STATE_BUFFERING
                isPlaying -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
        return PlaybackState
            .Builder()
            .setActions(actions)
            .setState(stateCode, PlaybackState.PLAYBACK_POSITION_UNKNOWN, playbackSpeed)
            .build()
    }
}
