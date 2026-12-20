package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/** One finalized native recording, owned exclusively by its conversation's review surface. */
internal data class VoiceReviewClip(
    val file: File,
    val durationMs: Long,
    val key: String = "review:${UUID.randomUUID()}",
    val accountRef: String? = null,
    val groupIdHex: String? = null,
)

/** Native playback seam: tests can exercise disposal without acquiring audio focus or opening a player. */
internal interface VoiceReviewPlayback {
    /** Prepares and plays this private take through the app audio owner. */
    suspend fun play(clip: VoiceReviewClip): Boolean

    /** Pauses only the named take, preserving playback position. */
    fun pause(key: String)

    /** Stops only the named take without interrupting a different conversation. */
    fun stop(key: String)

    /** Reports playback ownership so a tap can toggle pause safely. */
    fun isPlaying(key: String): Boolean

    /** Moves the named take's loaded preview; false when another clip owns the player. */
    fun seekTo(
        key: String,
        positionMs: Int,
    ): Boolean = false
}

/** Uses the existing app-wide player, audio focus arbitration and cancellation-safe preparation. */
internal object NativeVoiceReviewPlayback : VoiceReviewPlayback {
    /** Starts native preparation bound to the owning account so a draft cannot leak across accounts. */
    override suspend fun play(clip: VoiceReviewClip): Boolean {
        val source =
            clip.accountRef?.takeIf(String::isNotBlank)?.let { accountRef ->
                VoicePlaybackSource(
                    accountRef = accountRef,
                    groupIdHex = clip.groupIdHex.orEmpty(),
                    messageIdHex = "",
                    title = "",
                    focusMessage = false,
                    navigable = false,
                )
            }
        return VoicePlaybackController.play(clip.key, clip.file, source = source) in
            setOf(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.PlaybackStartResult.Resumed,
            )
    }

    /** Retains position only when this preview still owns the player. */
    override fun pause(key: String) {
        if (VoicePlaybackController.state.value.key == key) VoicePlaybackController.pause()
    }

    /** Invalidates in-flight preparation only if this preview still owns its native key. */
    override fun stop(key: String) {
        if (VoicePlaybackController.state.value.key == key) VoicePlaybackController.stop()
    }

    /** Seeks only while this preview owns its native key. */
    override fun seekTo(
        key: String,
        positionMs: Int,
    ): Boolean = VoicePlaybackController.seekTo(key, positionMs)

    /** Reads the native playing state without treating another clip as this review. */
    override fun isPlaying(key: String): Boolean {
        val state = VoicePlaybackController.state.value
        return state.key == key && state.isPlaying
    }
}

/**
 * Owns unsent recordings and their callbacks until explicit Send or disposal. Captured actions are
 * admitted by clip identity and the live account/runtime predicate; disposal can also revoke a Send
 * while the native sender reads the file, before it queues an attachment. Once the sender seeds the
 * optimistic row, that row owns the take and this review lets go of it in the same turn.
 */
@Stable
@Suppress("LongParameterList", "TooManyFunctions") // Review state owns playback and send actions.
internal class VoiceRecordingReview(
    private val scope: CoroutineScope,
    private val ownerIsCurrent: () -> Boolean,
    private val send: (File, Long, () -> Boolean, (Boolean) -> Unit) -> Unit,
    private val onSendFailure: () -> Unit = {},
    private val onPlaybackFailure: () -> Unit = {},
    private val playback: VoiceReviewPlayback = NativeVoiceReviewPlayback,
    private val deleteFile: (File) -> Boolean = { file ->
        runCatching { file.delete() || !file.exists() }.getOrDefault(false)
    },
    private val onReviewPresenceChanged: (Boolean) -> Unit = {},
    private val onSendInterrupted: () -> Unit = {},
    private val onDiscardFailure: () -> Unit = {},
    private val onAcceptedFile: ((File) -> Unit)? = null,
    val waveformDomain: dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain? = null,
    private val accountRef: String? = null,
    private val groupIdHex: String? = null,
    private val deleteDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val deleteScope = CoroutineScope(SupervisorJob() + deleteDispatcher)

    /** Deletes [file] off Main via [deleteDispatcher] so review disposal/rejections never block UI. */
    private fun deleteFileAsync(file: File) {
        deleteScope.launch { runCatching { deleteFile(file) } }
    }

    var clip: VoiceReviewClip? by mutableStateOf(null)
        private set
    var isSending: Boolean by mutableStateOf(false)
        private set
    private var pendingSend: Any? = null
    private var released = false
    private var playbackJob: Job? = null

    /** Receives the completed encoder file without queuing or uploading it. */
    fun offer(
        file: File,
        durationMs: Long,
    ): Boolean {
        if (!isCurrent() || durationMs <= 0L) {
            deleteFileAsync(file)
            return false
        }
        clip?.let { discard(it) }
        clip = VoiceReviewClip(file, durationMs, accountRef = accountRef, groupIdHex = groupIdHex)
        onReviewPresenceChanged(true)
        return true
    }

    /**
     * Presents a draft kept by the process-level owner. The owner keeps the file: adopting never deletes it, and an
     * owner change or disposal only stops presenting it.
     */
    fun adopt(
        file: File,
        durationMs: Long,
    ): Boolean {
        if (!isCurrent() || durationMs <= 0L) return false
        if (clip?.file != file) {
            clip?.let(::clearClip)
            clip = VoiceReviewClip(file, durationMs, accountRef = accountRef, groupIdHex = groupIdHex)
            onReviewPresenceChanged(true)
        }
        return true
    }

    /** Replays or pauses only the clip whose visible control was invoked. */
    fun togglePlayback(expected: VoiceReviewClip) {
        if (!owns(expected) || isSending) return
        if (playback.isPlaying(expected.key)) {
            playback.pause(expected.key)
            return
        }
        playbackJob?.cancel()
        playbackJob =
            scope.launch {
                if (!owns(expected)) return@launch
                val started = playback.play(expected)
                if (!owns(expected)) {
                    playback.stop(expected.key)
                } else if (!started) {
                    onPlaybackFailure()
                }
            }
    }

    /** Moves this take's loaded preview to [fraction] of its length. */
    fun seek(
        expected: VoiceReviewClip,
        fraction: Float,
    ) {
        if (!owns(expected) || isSending) return
        playback.seekTo(expected.key, (fraction.coerceIn(0f, 1f) * expected.durationMs).toInt())
    }

    /** Discards this exact take, leaving any replacement take untouched. */
    fun discard(expected: VoiceReviewClip): Boolean {
        if (clip !== expected) return false
        clearClip(expected)
        deleteFileAsync(expected.file)
        return true
    }

    /** Revokes presentation of a take that has already left the process-level owner. */
    fun clearAdopted() {
        clip?.let(::clearClip)
    }

    /** Drops the visible take and revokes its pending playback and Send callbacks. */
    private fun clearClip(expected: VoiceReviewClip) {
        stopPlayback(expected)
        pendingSend = null
        isSending = false
        clip = null
        // Disposal retains the non-sensitive recreation warning.
        if (!released) onReviewPresenceChanged(false)
    }

    /** A user discard clears the clip only after the exact take has been durably consumed. */
    fun discardByUser(expected: VoiceReviewClip): Boolean {
        val discarded = !isSending && owns(expected) && commitDiscard(expected)
        if (discarded) clearClip(expected)
        return discarded
    }

    /** Report a storage refusal while the user can still retry the same clip. */
    private fun commitDiscard(expected: VoiceReviewClip): Boolean {
        val discarded = deleteFile(expected.file)
        if (!discarded) onDiscardFailure()
        return discarded
    }

    /** Starts a fresh native locked recording only after discarding the current review. */
    fun recordAgain(
        expected: VoiceReviewClip,
        start: () -> Unit,
    ) {
        if (discardByUser(expected)) start()
    }

    /** Retains the take until the native queue seeds it; rejection leaves the same recording ready to retry. */
    @Suppress("TooGenericExceptionCaught") // Dispatch can fail synchronously; retain the take and rethrow cancellation.
    fun send(expected: VoiceReviewClip): Boolean {
        if (!owns(expected) || isSending) return false
        stopPlayback(expected)
        val token = Any()
        pendingSend = token
        isSending = true
        try {
            send(
                expected.file,
                expected.durationMs,
                { owns(expected) && pendingSend === token },
                { accepted -> finishSend(expected, token, accepted) },
            )
        } catch (failure: Exception) {
            finishSend(expected, token, false)
            if (failure is CancellationException) throw failure
        }
        return true
    }

    /** Settles only the attempt that is still pending for this exact clip; replacements and newer sends win. */
    private fun finishSend(
        expected: VoiceReviewClip,
        token: Any,
        accepted: Boolean,
    ) {
        if (pendingSend !== token || clip !== expected) return
        pendingSend = null
        isSending = false
        if (accepted) {
            clip = null
            onReviewPresenceChanged(false)
            onAcceptedFile?.invoke(expected.file) ?: deleteFileAsync(expected.file)
        } else if (isCurrent()) {
            onSendFailure()
        }
    }

    /** A quick native restart invalidates the preceding tail's review without affecting the new recorder. */
    fun discardForNewRecording() {
        clip?.let { discard(it) }
    }

    /**
     * Revokes callbacks immediately, then removes the unsent private file and its player. A Send still
     * preparing is revoked too, so the user hears that it was not sent.
     */
    fun release() {
        if (released) return
        if (isSending && ownerIsCurrent()) onSendInterrupted()
        released = true
        clip?.let { discard(it) }
        playbackJob?.cancel()
        playbackJob = null
    }

    /**
     * The chat closed while its draft lives on with the process-level owner: revoke callbacks and a preparing Send
     * (saying so) and stop playback, but keep the file for the next visit.
     */
    fun detach() {
        if (released) return
        if (isSending && ownerIsCurrent()) onSendInterrupted()
        released = true
        clip?.let(::stopPlayback)
        pendingSend = null
        isSending = false
        clip = null
        playbackJob?.cancel()
        playbackJob = null
    }

    /** Guards both immediate UI actions and the sender's post-read queue boundary. */
    private fun isCurrent(): Boolean = !released && ownerIsCurrent()

    /** A callback captured from an older review cannot operate on its replacement. */
    private fun owns(expected: VoiceReviewClip): Boolean = clip === expected && isCurrent()

    /** Cancels preparation before stopping only this review's playback identity. */
    private fun stopPlayback(expected: VoiceReviewClip) {
        playbackJob?.cancel()
        playbackJob = null
        playback.stop(expected.key)
    }
}
