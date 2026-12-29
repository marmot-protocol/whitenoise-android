package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import java.io.File

/**
 * Voice-message capture wrapper around `MediaRecorder`.
 *
 * - Encodes mono AAC-LC in an MP4 (`.m4a`) container at 16 kHz. The bitrate is
 *   driven by the user's media-quality setting via [bitrateBps] (default
 *   [DEFAULT_BITRATE_BPS] = 64 kbps "Standard"). Even the lowest level
 *   (32 kbps) yields ~4 KB/s, comfortably below the album-byte cap for
 *   anything short of a multi-minute monologue, and AAC-LC is decodable by
 *   the receive-side `MediaPlayer` without any extra dependency.
 * - One recorder per outgoing message — instantiate, [start], then either
 *   [stop] (commit + return the file with duration) or [cancel] (drop the
 *   file and release the recorder).
 *
 * NOT thread-safe. Call from a single owner — the composer's coroutine.
 */
internal interface VoiceRecordingSession {
    val captureInterrupted: Boolean get() = false

    /** Begins capture or reports the preparation failure to the caller. */
    fun start()

    /**
     * Tells the person the microphone is live, once, after [start] returned and while the take is still wanted.
     * It may block for the length of the cue. A failed or cancelled start never gets here.
     */
    fun announceStarted() {}

    /** Finalizes captured audio, returning null when no usable payload can be produced. */
    fun stop(): VoiceRecordingResult?

    /** Discards capture without handing a file to the review owner. */
    fun cancel()

    /** Suspends capture in place; the take continues in the same file on [resume]. */
    fun pause() {}

    /** Continues a paused take. */
    fun resume() {}
}

/**
 * Starts capture and, when [stillWanted] says the take was not cancelled meanwhile, announces it.
 *
 * Both run on the recorder's thread, so nothing can use the recorder between its start and its cue.
 */
internal fun VoiceRecordingSession.startAnnounced(stillWanted: () -> Boolean) {
    start()
    if (stillWanted()) announceStarted()
}

/**
 * Plays the start cue while a recorder that is already capturing writes nothing, so the cue cannot be heard in the
 * take, and returns for how many nanoseconds capture was held.
 *
 * The microphone is open by now, which is what the cue says. [pause] holds the encoder before the sound is asked
 * for, and [resume] releases it when [MicrophoneStartCue.sound] returns, which is when the tone has left the
 * speaker. A cue nobody would hear, as in silent mode, holds nothing, and a recorder that cannot be held gets no
 * cue.
 */
internal fun MicrophoneStartCue.soundWithCaptureHeld(
    pause: () -> Unit,
    resume: () -> Unit,
    nanoTime: () -> Long = System::nanoTime,
): Long {
    if (!audibleNow() || runCatching(pause).isFailure) return 0L
    val heldAtNanos = nanoTime()
    try {
        sound()
    } finally {
        resume()
    }
    return nanoTime() - heldAtNanos
}

internal data class VoiceRecordingResult(
    val file: File,
    val durationMs: Long,
)

internal class VoiceRecorder(
    private val context: Context,
    private val outputFile: File,
    private val bitrateBps: Int = DEFAULT_BITRATE_BPS,
    private val startCue: MicrophoneStartCue = AndroidMicrophoneStartCue.shared(context),
) : VoiceRecordingSession {
    private var recorder: MediaRecorder? = null
    private var startedAtNanos: Long = 0L
    private var pausedAtNanos: Long? = null
    private var pausedTotalNanos: Long = 0L

    @Volatile
    override var captureInterrupted: Boolean = false
        private set

    @Volatile
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    val isRecording: Boolean get() = recorder != null

    /**
     * Begin capture. Throws if the underlying `MediaRecorder` can't be
     * primed (typically a missing permission or a busy mic) — the caller
     * surfaces a toast and skips the send. The draft owner creates the directory before capture can start.
     */
    override fun start() {
        require(recorder == null) { "VoiceRecorder.start called twice" }
        // API 31+ has a context-aware ctor that lets the platform attribute
        // mic usage to the app for the privacy indicator. Older releases
        // get the legacy ctor.
        val r =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        try {
            captureInterrupted = false
            val callback =
                object : AudioManager.AudioRecordingCallback() {
                    /** Marks interruption only when this still-registered recorder is silenced by Android. */
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                        // MediaRecorder scopes this callback to its own capture.
                        // Never infer interruption from quiet audio or another app.
                        if (recordingCallback === this && configs.any { it.isClientSilenced }) {
                            captureInterrupted = true
                        }
                    }
                }
            recordingCallback = callback
            r.registerAudioRecordingCallback(context.mainExecutor, callback)
            r.setOnErrorListener { _, _, _ -> captureInterrupted = true }
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(SAMPLE_RATE_HZ)
            r.setAudioChannels(1)
            r.setAudioEncodingBitRate(bitrateBps)
            r.setOutputFile(outputFile.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            startedAtNanos = System.nanoTime()
            pausedAtNanos = null
            pausedTotalNanos = 0L
        } catch (t: Throwable) {
            // The MediaRecorder state machine is unforgiving: a failed
            // prepare/start leaves the instance unusable, so release it and
            // wipe any partial file rather than handing the caller a stub.
            release(r)
            runCatching { outputFile.delete() }
            throw t
        }
    }

    /**
     * Plays the start cue with the encoder held, and leaves the held stretch out of the take's length. A recorder
     * Android already silenced is not listening, so it is not announced.
     */
    override fun announceStarted() {
        val r = recorder?.takeUnless { captureInterrupted } ?: return
        startedAtNanos += startCue.soundWithCaptureHeld(r::pause, r::resume)
    }

    /**
     * Stop the recording and return the captured payload. Returns null when
     * the underlying `MediaRecorder.stop()` failed (typically a record that
     * was too short for the encoder to finalize the MP4 atom — the file is
     * unusable). The recorder is released either way; safe to discard the
     * instance after.
     */
    override fun stop(): VoiceRecordingResult? {
        val r = recorder ?: return null
        recorder = null
        return try {
            val stoppedAtNanos = pausedAtNanos ?: System.nanoTime()
            r.stop()
            val capturedNanos = stoppedAtNanos - startedAtNanos - pausedTotalNanos
            val durationMs = (capturedNanos / 1_000_000L).coerceAtLeast(0L)
            release(r)
            if (outputFile.length() <= 0L) {
                runCatching { outputFile.delete() }
                null
            } else {
                VoiceRecordingResult(outputFile, durationMs)
            }
        } catch (t: Throwable) {
            // MediaRecorder.stop() throws RuntimeException when stop is
            // called before any audio was captured (the encoder hasn't
            // emitted a valid atom yet). Drop the partial file and signal
            // failure to the caller without crashing the composer.
            Log.w("VoiceRecorder", "stop() failed; discarding partial recording", t.takeIf { BuildConfig.DEBUG })
            release(r)
            runCatching { outputFile.delete() }
            null
        }
    }

    /**
     * Abort the recording and discard the file. Safe to call at any time —
     * a no-op when not recording.
     */
    override fun cancel() {
        val r = recorder ?: return
        recorder = null
        runCatching { r.stop() }
        release(r)
        runCatching { outputFile.delete() }
    }

    override fun pause() {
        val r = recorder ?: return
        if (pausedAtNanos != null) return
        r.pause()
        pausedAtNanos = System.nanoTime()
    }

    override fun resume() {
        val r = recorder ?: return
        val pausedAt = pausedAtNanos ?: return
        r.resume()
        pausedTotalNanos += System.nanoTime() - pausedAt
        pausedAtNanos = null
    }

    /** Retires the recording callback before releasing the native recorder. */
    private fun release(recorder: MediaRecorder) {
        val callback = recordingCallback
        recordingCallback = null
        if (callback != null) runCatching { recorder.unregisterAudioRecordingCallback(callback) }
        runCatching { recorder.release() }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000

        /** Default AAC-LC bitrate — 64 kbps matches the "Standard" media-quality level. */
        const val DEFAULT_BITRATE_BPS = 64_000
        const val MIME_TYPE = "audio/mp4"
        const val FILE_EXTENSION = "m4a"
    }
}
