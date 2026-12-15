package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Holds one recognition generation's terminal callback until its caller-owned audio is durable.
 *
 * A provider pipe can close before the microphone thread has sealed the final partial chunk. When
 * Paste or Send requested capture closure, waiting for both boundaries prevents the controller
 * from observing an empty queue and completing before the tail becomes available.
 * A fresh barrier is owned by every [ConversationDictationRecognitionSession] generation.
 */
internal class ConversationDictationCallerAudioCompletionBarrier(
    private val dispatch: (() -> Unit) -> Unit,
) {
    private val captureClosureRequired = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)

    /** Makes every subsequent terminal callback wait for the shared capture to close. */
    fun requireCaptureClosure() {
        captureClosureRequired.set(true)
    }

    /** Delivers a provider-microphone result through the same exactly-once generation fence. */
    fun deliverImmediately(delivery: () -> Unit) {
        dispatch { deliverOnce(delivery) }
    }

    /**
     * Waits for the active provider feed, then rechecks the stop boundary on the dispatch thread.
     * Rechecking after feed closure covers a Paste or Send click racing an already-returned result.
     */
    fun deliver(
        onFeedClosed: ((() -> Unit) -> Unit),
        onCaptureClosed: ((() -> Unit) -> Unit),
        delivery: () -> Unit,
    ) {
        onFeedClosed {
            dispatch {
                if (captureClosureRequired.get()) {
                    onCaptureClosed { dispatch { deliverOnce(delivery) } }
                } else {
                    deliverOnce(delivery)
                }
            }
        }
    }

    /** Suppresses platform error/result duplicates for the same recognizer generation. */
    private fun deliverOnce(delivery: () -> Unit) {
        if (delivered.compareAndSet(false, true)) delivery()
    }
}

private const val PCM16_BYTES_PER_FRAME = 2
private const val PROGRESS_INTERVAL_MILLIS = 1_000L
private const val BYTE_MASK = 0xFF
private const val HIGH_BYTE_SHIFT = 8

/** Privacy-safe running totals for one logical capture. */
internal class CallerAudioProgress(
    private val elapsedRealtime: () -> Long,
) {
    private val startedAt = elapsedRealtime()
    private var lastReport = startedAt
    private var totalBytes = 0L
    private var intervalPeak = 0f
    private var speechReported = false
    var stopReason: String? = null

    /** Accumulates byte counts and peak levels, emitting periodic diagnostics without storing speech content. */
    fun record(
        frames: Int,
        peak: Float,
        bufferedBytes: Int,
    ) {
        totalBytes += frames.toLong() * PCM16_BYTES_PER_FRAME
        intervalPeak = max(intervalPeak, peak)
        if (!speechReported && intervalPeak >= CALLER_AUDIO_SPEECH_PEAK) {
            speechReported = true
            conversationDictationDiagnostic(
                "event=caller_audio_speech_detected ms=${elapsed()} " +
                    "peak=${format(intervalPeak)}",
            )
        }
        val now = elapsedRealtime()
        if (now - lastReport >= PROGRESS_INTERVAL_MILLIS) {
            lastReport = now
            conversationDictationDiagnostic(
                "event=caller_audio_progress ms=${elapsed()} bytes=$totalBytes buffered=$bufferedBytes " +
                    "peak=${format(intervalPeak)}",
            )
            intervalPeak = 0f
        }
    }

    /** Reports the capture stop cause and retained-byte count without exposing PCM or transcript text. */
    fun reportClosed(bufferedBytes: Int) {
        conversationDictationDiagnostic(
            "event=caller_audio_closed reason=${stopReason ?: "stopped"} bytes=$totalBytes " +
                "buffered=$bufferedBytes ms=${elapsed()} heard_speech=$speechReported",
        )
    }

    /** Uses the monotonic clock to measure capture duration independently of wall-clock changes. */
    private fun elapsed(): Long = elapsedRealtime() - startedAt

    /** Formats diagnostic peak levels with a stable decimal separator across device locales. */
    private fun format(peak: Float): String = String.format(Locale.US, "%.3f", peak)
}

/** Writes `count` samples as little-endian PCM 16-bit, the encoding declared to the provider. */
internal fun conversationDictationEncodePcm16(
    samples: ShortArray,
    count: Int,
    destination: ByteArray,
) {
    for (index in 0 until count) {
        val sample = samples[index].toInt()
        destination[index * PCM16_BYTES_PER_FRAME] = (sample and BYTE_MASK).toByte()
        destination[index * PCM16_BYTES_PER_FRAME + 1] = ((sample shr HIGH_BYTE_SHIFT) and BYTE_MASK).toByte()
    }
}

/** Loudest sample in the range, normalised to 0..1, so logs can distinguish silence from speech. */
internal fun conversationDictationPeak(
    samples: ShortArray,
    count: Int,
): Float {
    var peak = 0
    for (index in 0 until count) peak = max(peak, abs(samples[index].toInt()))
    return peak / CALLER_AUDIO_SHORT_FULL_SCALE
}

/** One capture-scoped focus request; the recognizer's later transcript drain never owns media focus. */
internal class ConversationDictationAudioFocusLease(
    private val requestFocus: (onChange: (Int) -> Unit, onSurrender: () -> Unit) -> Boolean,
    private val abandonFocus: () -> Unit,
    private val postToMain: (() -> Unit) -> Unit,
    private val endCapture: () -> Unit,
) {
    private val lock = Any()
    private var nextGeneration = 0L
    private var activeGeneration: Long? = null
    private var captureEndRequested = false

    /** A second acquisition without a capture close is a lifecycle error, not a new focus lease. */
    fun acquire(): Boolean {
        val generation =
            synchronized(lock) {
                if (activeGeneration != null) return false
                (++nextGeneration).also {
                    activeGeneration = it
                    captureEndRequested = false
                }
            }
        val granted =
            runCatching {
                requestFocus(
                    { change ->
                        when (change) {
                            AudioManager.AUDIOFOCUS_LOSS,
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                            -> requestCaptureEnd(generation)
                            // Duck and its paired gain do not restart or terminate microphone capture.
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                            AudioManager.AUDIOFOCUS_GAIN,
                            -> Unit
                        }
                    },
                    { requestCaptureEnd(generation) },
                )
            }.getOrDefault(false)
        if (!granted) {
            synchronized(lock) {
                if (activeGeneration == generation) activeGeneration = null
            }
        }
        return granted
    }

    /** Abandon once, before validation or delivery; disabled sessions never call this. */
    fun release() {
        val owned =
            synchronized(lock) {
                if (activeGeneration == null) {
                    false
                } else {
                    activeGeneration = null
                    true
                }
            }
        if (owned) abandonFocus()
    }

    private fun requestCaptureEnd(generation: Long) {
        val shouldPost =
            synchronized(lock) {
                if (activeGeneration != generation || captureEndRequested) {
                    false
                } else {
                    captureEndRequested = true
                    true
                }
            }
        if (shouldPost) {
            postToMain {
                val stillOwned = synchronized(lock) { activeGeneration == generation }
                if (stillOwned) endCapture()
            }
        }
    }

    companion object {
        /** The shared arbiter keeps voice playback, TTS, and dictation from owning focus simultaneously. */
        fun android(
            context: Context,
            endCapture: () -> Unit,
        ): ConversationDictationAudioFocusLease {
            val mainHandler = Handler(Looper.getMainLooper())
            return ConversationDictationAudioFocusLease(
                requestFocus = { onChange, onSurrender ->
                    AudioFocusOwner.attach(context)
                    AudioFocusOwner.acquireWithFocusChanges(
                        owner = AudioFocusOwner.Owner.Dictation,
                        audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                        focusGain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                        onFocusChange = onChange,
                        onOwnerSurrender = onSurrender,
                    )
                },
                abandonFocus = { AudioFocusOwner.release(AudioFocusOwner.Owner.Dictation) },
                postToMain = { mainHandler.post(it) },
                endCapture = endCapture,
            )
        }
    }
}
