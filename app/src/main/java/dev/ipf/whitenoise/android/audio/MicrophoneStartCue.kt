package dev.ipf.whitenoise.android.audio

import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/** The short sound that tells the person the microphone is listening. */
internal interface MicrophoneStartCue {
    /** Whether [sound] would be heard now: false in silent or vibrate mode and while a screen reader speaks. */
    fun audibleNow(): Boolean

    /**
     * Plays the cue and returns when it has left the speaker, about a fifth of a second later, so never call it on
     * Main. False means nothing was played.
     */
    fun sound(): Boolean
}

/**
 * The cue itself: an original 80 ms tone, synthesized here, so no recording or third-party sample ships.
 *
 * It is 880 Hz with a second partial at 1760 Hz a fifth as strong, under a 6 ms raised-cosine attack, a 30 ms
 * exponential decay and a 15 ms raised-cosine release, scaled to a peak of 0.3 of full scale (about -10 dBFS).
 */
internal object MicrophoneStartCueTone {
    const val SAMPLE_RATE_HZ = 48_000
    const val DURATION_MILLIS = 80L

    private const val FUNDAMENTAL_HZ = 880.0
    private const val SECOND_PARTIAL_GAIN = 0.2
    private const val ATTACK_SECONDS = 0.006
    private const val DECAY_SECONDS = 0.030
    private const val RELEASE_SECONDS = 0.015
    private const val PEAK = 0.3

    /** Mono PCM16 samples of the whole cue, starting and ending at zero. */
    fun pcm16(): ShortArray {
        val count = (SAMPLE_RATE_HZ * DURATION_MILLIS / MILLIS_PER_SECOND).toInt()
        val duration = count.toDouble() / SAMPLE_RATE_HZ
        val shaped =
            DoubleArray(count) { index ->
                val time = index.toDouble() / SAMPLE_RATE_HZ
                val attack = raisedCosine(time / ATTACK_SECONDS)
                val release = raisedCosine((duration - time) / RELEASE_SECONDS)
                val partials =
                    sin(2 * PI * FUNDAMENTAL_HZ * time) + SECOND_PARTIAL_GAIN * sin(4 * PI * FUNDAMENTAL_HZ * time)
                attack * release * exp(-time / DECAY_SECONDS) * partials
            }
        val scale = PEAK / shaped.maxOf { abs(it) }
        return ShortArray(count) { (shaped[it] * scale * Short.MAX_VALUE).roundToInt().toShort() }
    }

    /** Rises smoothly from 0 at [progress] 0 to 1 at 1 and stays there. */
    private fun raisedCosine(progress: Double): Double = (1 - cos(PI * progress.coerceIn(0.0, 1.0))) / 2

    private const val MILLIS_PER_SECOND = 1_000L
}

/**
 * The stretch of time in which the cue can reach the microphone.
 *
 * Dictation that records for itself keeps capturing while the cue sounds, so the samples of this stretch are
 * replaced with silence. The cue then is neither speech for the silence timers nor audio for the speech service.
 * The stretch starts when the cue is asked for and ends when its player says the sound is over, so a slow start of
 * the output lengthens it instead of letting the tone through.
 */
internal class MicrophoneStartCueWindow {
    @Volatile
    private var stretch: LongRange? = null

    /** Starts the stretch at [nowMillis]. It ends by itself after [LONGEST_MILLIS] if [close] never comes. */
    fun open(nowMillis: Long) {
        stretch = nowMillis..nowMillis + LONGEST_MILLIS
    }

    /** Ends the stretch at [nowMillis], when the cue has left the speaker. */
    fun close(nowMillis: Long) {
        val open = stretch ?: return
        stretch = open.first..nowMillis.coerceIn(open.first, open.last)
    }

    /**
     * Zeroes the part of a read that falls inside the stretch and returns how many samples that was.
     *
     * [readEndMillis] is when the read returned, its last sample's time. Earlier samples are dated back from it,
     * and the stretch is taken [INPUT_DELAY_ALLOWANCE_MILLIS] longer, because a read returns what the microphone
     * heard a little earlier.
     */
    fun silence(
        samples: ShortArray,
        count: Int,
        readEndMillis: Long,
        sampleRateHz: Int,
    ): Int {
        val open = stretch ?: return 0
        if (count <= 0) return 0
        val readStartMillis = readEndMillis - count * MILLIS_PER_SECOND / sampleRateHz
        val from = ((open.first - readStartMillis) * sampleRateHz / MILLIS_PER_SECOND).coerceIn(0L, count.toLong())
        val until =
            ((open.last + INPUT_DELAY_ALLOWANCE_MILLIS - readStartMillis) * sampleRateHz / MILLIS_PER_SECOND)
                .coerceIn(0L, count.toLong())
        if (until <= from) return 0
        samples.fill(0, from.toInt(), until.toInt())
        return (until - from).toInt()
    }

    companion object {
        /** No cue takes this long, so a player that never reports back cannot silence a whole dictation. */
        const val LONGEST_MILLIS = 1_000L
        const val INPUT_DELAY_ALLOWANCE_MILLIS = 50L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}

/** The one stretch every app-owned dictation capture of this process honours. */
internal val microphoneStartCueWindow = MicrophoneStartCueWindow()

/** Reads from [this] device with the samples of the cue's stretch replaced by silence. */
internal fun ConversationDictationAudioCaptureDevice.silentDuringStartCue(
    window: MicrophoneStartCueWindow = microphoneStartCueWindow,
    sampleRateHz: Int = CALLER_AUDIO_SAMPLE_RATE_HZ,
    elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
): ConversationDictationAudioCaptureDevice {
    val device = this
    return object : ConversationDictationAudioCaptureDevice by device {
        /** Passes the read through, then silences whatever part of it the cue could have reached. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int =
            device.read(target, waitForSamples).also { read ->
                window.silence(target, read, elapsedRealtime(), sampleRateHz)
            }
    }
}
