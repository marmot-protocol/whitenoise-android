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
    @Volatile
    private var activeFile: File? = null
    private val queuedFilesLock = Any()
    private val queuedFileCounts = HashMap<String, Int>()

    /** Tracks a queued play on [file] so a superseded request never retires a file another queued play needs. */
    suspend fun withQueuedFile(
        file: File,
        block: suspend (onHandedOff: () -> Unit) -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        val path = file.absolutePath.takeIf { isEphemeralPlaybackFileName(file.name) }
        if (path != null) {
            synchronized(queuedFilesLock) { queuedFileCounts[path] = (queuedFileCounts[path] ?: 0) + 1 }
        }
        var handedOff = false
        return try {
            block { handedOff = true }
        } finally {
            if (path != null) {
                val stillQueued =
                    synchronized(queuedFilesLock) {
                        val remaining = (queuedFileCounts[path] ?: 0) - 1
                        if (remaining > 0) {
                            queuedFileCounts[path] = remaining
                            true
                        } else {
                            queuedFileCounts.remove(path)
                            false
                        }
                    }
                if (!handedOff && !stillQueued && path != activeFile?.absolutePath) {
                    EphemeralPlaybackStore.retireIfUnadopted(file)
                }
            }
        }
    }

    /**
     * Atomically holds an ephemeral [file] across validation and preparation inside one `try/finally` so cancellation
     * during IO validation can never leak a hold. Refuses files revoked by message removal/expiry, and retires any
     * unadopted incoming file whose path differs from the active player's file (even on [Resumed] or [FocusDenied]).
     */
    suspend fun withPreparedFile(
        file: File,
        hasActivePlayer: () -> Boolean,
        block: suspend () -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        val isEphemeral = isEphemeralPlaybackFileName(file.name)
        val held = acquireForPreparation(file, isEphemeral)
        if (isEphemeral && held == null) return VoicePlaybackController.PlaybackStartResult.Superseded
        return runWithPreparedHold(file, held, hasActivePlayer, block)
    }

    /** Runs [block] while protecting [held], retiring any unadopted ephemeral file in `finally`. */
    private suspend fun runWithPreparedHold(
        file: File,
        held: File?,
        hasActivePlayer: () -> Boolean,
        block: suspend () -> VoicePlaybackController.PlaybackStartResult,
    ): VoicePlaybackController.PlaybackStartResult {
        var adopted = false
        var keepExisting = false
        return try {
            val blockedResult = preStartRejection(file, held)
            blockedResult ?: block().also { result ->
                val started = result == VoicePlaybackController.PlaybackStartResult.Started
                val active = hasActivePlayer()
                if (held != null && started && active) {
                    activeFile = held
                    adopted = true
                } else if (shouldPreserveExistingHold(result, held, active)) {
                    keepExisting = true
                }
            }
        } finally {
            if (held != null && !adopted) {
                if (keepExisting) releaseCacheFileInUse(held) else releaseAndRetire(held)
            }
        }
    }

    /** Rejects preparation before starting if [file] was revoked by removal or swept from disk. */
    private suspend fun preStartRejection(
        file: File,
        held: File?,
    ): VoicePlaybackController.PlaybackStartResult? =
        when {
            EphemeralPlaybackStore.isPurgedByRemoval(file) -> VoicePlaybackController.PlaybackStartResult.Superseded
            held != null && !withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(held) } ->
                VoicePlaybackController.PlaybackStartResult.Superseded
            EphemeralPlaybackStore.isPurgedByRemoval(file) -> VoicePlaybackController.PlaybackStartResult.Superseded
            else -> null
        }

    /** Keeps an existing or queued hold when [held] must not be retired on resume, denied focus, or stale fence. */
    private fun shouldPreserveExistingHold(
        result: VoicePlaybackController.PlaybackStartResult,
        held: File?,
        hasActivePlayer: Boolean,
    ): Boolean {
        val path = held?.absolutePath ?: return false
        val sameAsActive = path == activeFile?.absolutePath
        val neededByQueued =
            result == VoicePlaybackController.PlaybackStartResult.Superseded &&
                synchronized(queuedFilesLock) { (queuedFileCounts[path] ?: 0) > 1 }
        val preservedOutcome =
            result == VoicePlaybackController.PlaybackStartResult.Resumed ||
                (result == VoicePlaybackController.PlaybackStartResult.Superseded && hasActivePlayer) ||
                (result == VoicePlaybackController.PlaybackStartResult.FocusDenied && activeFile != null)
        return neededByQueued || (sameAsActive && preservedOutcome)
    }

    /** True when [file] was revoked by message removal/expiry and must never start playing. */
    fun isRevoked(file: File): Boolean =
        EphemeralPlaybackStore.isPurgedByRemoval(file) ||
            (isEphemeralPlaybackFileName(file.name) && !EphemeralPlaybackStore.isKnownFile(file))

    /** Reports whether one of the removed paths is the active playback input. */
    fun ownsAny(paths: Set<String>): Boolean = activeFile?.absolutePath in paths

    /** True when a non-transient pause occurs while backgrounded, so the ephemeral voice copy must not linger. */
    fun shouldStopOnPause(): Boolean = activeFile != null && EphemeralPlaybackStore.isAppBackgrounded()

    /** Releases the active player's hold and schedules immediate off-main deletion of its ephemeral playback file. */
    fun releaseActive() {
        val file = activeFile ?: return
        activeFile = null
        releaseAndRetire(file)
    }

    /** Atomically acquires a live or tracked hold on [file] before voice preparation starts. */
    private fun acquireForPreparation(
        file: File,
        isEphemeral: Boolean,
    ): File? =
        when {
            EphemeralPlaybackStore.tryAcquireLiveHold(file) -> file
            isEphemeral && EphemeralPlaybackStore.tryAcquireAnyTrackedHold(file) -> file
            else -> null
        }

    /** Retires [file] from reusable lookup and schedules deletion on final hold release. */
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
