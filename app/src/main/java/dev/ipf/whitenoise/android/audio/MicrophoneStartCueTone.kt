package dev.ipf.whitenoise.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The short sound that tells the person dictation is listening: an original 80 ms tone, synthesized here, so no
 * recording or third-party sample ships.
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
