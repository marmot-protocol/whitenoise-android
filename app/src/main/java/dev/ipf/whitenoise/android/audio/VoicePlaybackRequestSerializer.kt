package dev.ipf.whitenoise.android.audio

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class VoicePlaybackRequestSerializer {
    private val mutex = Mutex()

    /**
     * Runs playback state transitions with the controller mutex so a stale session cannot adopt a new player.
     */
    suspend fun <T> withSerializedPlayback(block: suspend () -> T): T = mutex.withLock { block() }
}
