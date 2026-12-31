package dev.ipf.whitenoise.android.audio

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

private const val PCM16_BYTES_PER_FRAME = 2

private const val DIGITAL_SILENCE_FRAMES = 2 * CALLER_AUDIO_SAMPLE_RATE_HZ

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
    private var skipReported = false
    private var digitalSilenceFrames = 0
    var stopReason: String? = null

    /** A working microphone always has some noise, so two seconds of exact zeros deserve a closer look. */
    val silentTooLong: Boolean get() = digitalSilenceFrames >= DIGITAL_SILENCE_FRAMES

    /** Follows the exact zeros of a silenced microphone, also while the buffer has no room for them. */
    fun listen(
        frames: Int,
        peak: Float,
    ) {
        digitalSilenceFrames = if (peak == 0f) digitalSilenceFrames + frames else 0
    }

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

    /** Reports once that a full buffer let digital silence go instead of ending the recording. */
    fun recordSkipped(bufferedBytes: Int) {
        if (skipReported) return
        skipReported = true
        conversationDictationDiagnostic("event=caller_audio_backpressure bytes=$bufferedBytes action=skip_quiet")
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

/** Loudest sample of little-endian PCM 16-bit [pcm], on the same 0..1 scale as [conversationDictationPeak]. */
internal fun conversationDictationPcm16Peak(
    pcm: ByteArray,
    start: Int = 0,
    end: Int = pcm.size,
): Float {
    var peak = 0
    for (low in start until end - 1 step PCM16_BYTES_PER_FRAME) {
        val sample = (pcm[low].toInt() and BYTE_MASK) or (pcm[low + 1].toInt() shl HIGH_BYTE_SHIFT)
        peak = max(peak, abs(sample))
    }
    return peak / CALLER_AUDIO_SHORT_FULL_SCALE
}
