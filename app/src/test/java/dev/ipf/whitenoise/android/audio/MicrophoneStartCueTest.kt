package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The synthesized cue is short, quiet and reproducible. */
class MicrophoneStartCueTest {
    /** The tone is 80 ms of 48 kHz audio that starts and ends at silence, so it cannot click. */
    @Test
    fun toneIsShortAndStartsAndEndsAtSilence() {
        val tone = MicrophoneStartCueTone.pcm16()

        assertEquals(3_840, tone.size)
        assertEquals(0, tone.first().toInt())
        assertTrue("the last sample is silent", abs(tone.last().toInt()) <= 1)
    }

    /** The loudest sample sits at 0.3 of full scale, well below a full-scale system sound. */
    @Test
    fun toneStaysQuiet() {
        val peak = MicrophoneStartCueTone.pcm16().maxOf { abs(it.toInt()) }

        assertEquals(0.3 * Short.MAX_VALUE, peak.toDouble(), 2.0)
    }

    /** The same parameters always give the same samples, so the cue is reproducible from the source alone. */
    @Test
    fun toneIsDeterministic() {
        assertArrayEquals(MicrophoneStartCueTone.pcm16(), MicrophoneStartCueTone.pcm16())
    }
}
