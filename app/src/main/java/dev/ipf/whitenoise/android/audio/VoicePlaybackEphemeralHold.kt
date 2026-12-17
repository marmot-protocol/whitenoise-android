package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns the active voice player's in-use hold on an ephemeral playback file so the file survives background sweeps
 * while playing or paused and is deleted immediately off-main when playback stops, completes, errors, or fails.
 */
internal class VoicePlaybackEphemeralHold {
    private var activeFile: File? = null

    /**
     * Atomically holds an ephemeral [file] across preparation so a player never starts without a cache hold even if
     * retirement or deferred deletion races playback start. Retires the held file unless adopted by a new player,
     * preserving any pre-existing active file when [block] merely resumes or refuses focus on it.
     */
    suspend fun withPreparedFile(
        file: File,
        hasActivePlayer: () -> Boolean,
        block: suspend () -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        val isEphemeral = isEphemeralPlaybackFileName(file.name)
        val held = acquireForPreparation(file, isEphemeral)
        val missingEphemeral =
            when {
                isEphemeral && held == null -> true
                held != null && !withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(held) } -> {
                    releaseAndRetire(held)
                    true
                }
                else -> false
            }
        return if (missingEphemeral) {
            VoicePlaybackController.PlaybackStartResult.PrepareFailed
        } else {
            runWithPreparedHold(held, hasActivePlayer, block)
        }
    }

    private suspend fun runWithPreparedHold(
        held: File?,
        hasActivePlayer: () -> Boolean,
        block: suspend () -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        var adopted = false
        var keepExisting = false
        return try {
            block().also { result ->
                val started = result == VoicePlaybackController.PlaybackStartResult.Started
                if (held != null && started && hasActivePlayer()) {
                    activeFile = held
                    adopted = true
                } else if (shouldPreserveExistingHold(result)) {
                    keepExisting = true
                }
            }
        } finally {
            if (held != null && !adopted) {
                if (keepExisting) releaseCacheFileInUse(held) else releaseAndRetire(held)
            }
        }
    }

    private fun shouldPreserveExistingHold(result: VoicePlaybackController.PlaybackStartResult): Boolean =
        result == VoicePlaybackController.PlaybackStartResult.Resumed ||
            (result == VoicePlaybackController.PlaybackStartResult.FocusDenied && activeFile != null)

    /** Releases the active player's hold and schedules immediate off-main deletion of its ephemeral playback file. */
    fun releaseActive() {
        val file = activeFile ?: return
        activeFile = null
        releaseAndRetire(file)
    }

    private fun acquireForPreparation(
        file: File,
        isEphemeral: Boolean,
    ): File? =
        when {
            EphemeralPlaybackStore.tryAcquireLiveHold(file) -> file
            isEphemeral && EphemeralPlaybackStore.tryAcquireAnyTrackedHold(file) -> file
            else -> null
        }

    private fun releaseAndRetire(file: File) {
        // Retain purge identity until final deletion so closed-conversation expiry sweeps still stop held audio.
        EphemeralPlaybackStore.retireHeldFile(file)
        AttachmentPlaintextCache.unprotectPublicationFile(file, deleteOnLastRelease = true)
    }
}

/** The target of a seek [player] accepted at [requestedAtMs] but has not yet reported complete. */
internal class VoicePendingSeek(
    val player: VoicePlaybackPlayer,
    val targetMs: Int,
    val requestedAtMs: Long,
)
