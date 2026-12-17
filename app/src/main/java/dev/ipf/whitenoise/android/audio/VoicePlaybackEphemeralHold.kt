package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import java.io.File

/**
 * Owns the active voice player's in-use hold on an ephemeral playback file so the file survives background sweeps
 * while playing or paused and is deleted immediately off-main when playback stops, completes, errors, or fails.
 */
internal class VoicePlaybackEphemeralHold {
    private var activeFile: File? = null

    /** Holds [file] across preparation if it is tracked in [EphemeralPlaybackStore], retiring it unless adopted. */
    suspend fun withPreparedFile(
        file: File,
        hasActivePlayer: () -> Boolean,
        block: suspend () -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        val alreadyActive = activeFile?.absolutePath == file.absolutePath
        val held =
            if (!alreadyActive && EphemeralPlaybackStore.isTrackedFile(file)) {
                file.also(::holdCacheFileInUse)
            } else {
                null
            }
        var adopted = false
        return try {
            block().also { result ->
                val started = result == VoicePlaybackController.PlaybackStartResult.Started
                if (held != null && started && hasActivePlayer()) {
                    activeFile = held
                    adopted = true
                }
            }
        } finally {
            if (held != null && !adopted) releaseAndRetire(held)
        }
    }

    /** Releases the active player's hold and schedules immediate off-main deletion of its ephemeral playback file. */
    fun releaseActive() {
        val file = activeFile ?: return
        activeFile = null
        releaseAndRetire(file)
    }

    private fun releaseAndRetire(file: File) {
        EphemeralPlaybackStore.forgetFile(file)
        AttachmentPlaintextCache.unprotectPublicationFile(file, deleteOnLastRelease = true)
    }
}

/** The target of a seek [player] accepted at [requestedAtMs] but has not yet reported complete. */
internal class VoicePendingSeek(
    val player: VoicePlaybackPlayer,
    val targetMs: Int,
    val requestedAtMs: Long,
)
