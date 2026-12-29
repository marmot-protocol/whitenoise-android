package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The synthesized cue is short and quiet, and a recorder that keeps running never keeps its sound. */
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

    /** The gate outlasts the tone by enough for the output's delay and the room. */
    @Test
    fun captureGateOutlastsTheTone() {
        assertTrue(MicrophoneStartCueTone.CAPTURE_GATE_MILLIS >= MicrophoneStartCueTone.DURATION_MILLIS + 150L)
    }

    /** Before any cue was played nothing is silenced. */
    @Test
    fun windowThatNeverOpenedSilencesNothing() {
        val samples = ShortArray(1_600) { 1_000 }

        val silenced = MicrophoneStartCueWindow(lengthMillis = 300L).silence(samples, samples.size, 5_000L, RATE)

        assertEquals(0, silenced)
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** A read that ends before the cue keeps every sample, so words spoken while starting survive. */
    @Test
    fun readBeforeTheWindowKeepsItsSamples() {
        val window = MicrophoneStartCueWindow(lengthMillis = 300L).apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(0, window.silence(samples, samples.size, readEndMillis = 1_000L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** A read that straddles the cue's start loses only the samples from the cue onwards. */
    @Test
    fun readAcrossTheWindowStartLosesOnlyItsLaterPart() {
        val window = MicrophoneStartCueWindow(lengthMillis = 300L).apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        // The read covers 960 to 1060 ms, so its last 60 ms are inside the window.
        assertEquals(960, window.silence(samples, samples.size, readEndMillis = 1_060L, sampleRateHz = RATE))
        assertTrue(samples.take(640).all { it.toInt() == 1_000 })
        assertTrue(samples.drop(640).all { it.toInt() == 0 })
    }

    /** A read wholly inside the window is silence. */
    @Test
    fun readInsideTheWindowIsSilenced() {
        val window = MicrophoneStartCueWindow(lengthMillis = 300L).apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(1_600, window.silence(samples, samples.size, readEndMillis = 1_200L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 0 })
    }

    /** A read that straddles the window's end keeps the samples after it. */
    @Test
    fun readAcrossTheWindowEndKeepsItsLaterPart() {
        val window = MicrophoneStartCueWindow(lengthMillis = 300L).apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        // The read covers 1250 to 1350 ms, so its first 50 ms are inside the window.
        assertEquals(800, window.silence(samples, samples.size, readEndMillis = 1_350L, sampleRateHz = RATE))
        assertTrue(samples.take(800).all { it.toInt() == 0 })
        assertTrue(samples.drop(800).all { it.toInt() == 1_000 })
    }

    /** A read after the window keeps every sample, and only the counted part of a short read is touched. */
    @Test
    fun readAfterTheWindowKeepsItsSamples() {
        val window = MicrophoneStartCueWindow(lengthMillis = 300L).apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(0, window.silence(samples, 800, readEndMillis = 1_400L, sampleRateHz = RATE))
        assertEquals(0, window.silence(samples, 0, readEndMillis = 1_100L, sampleRateHz = RATE))
        assertEquals(0, window.silence(samples, -1, readEndMillis = 1_100L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** The default window covers the capture gate plus the microphone's own delay. */
    @Test
    fun defaultWindowCoversTheGateAndTheInputDelay() {
        val window = MicrophoneStartCueWindow().apply { open(0L) }
        val samples = ShortArray(RATE) { 1_000 }

        // One second of audio that ends at 1000 ms: the first 300 ms are inside the window.
        assertEquals(4_800, window.silence(samples, samples.size, readEndMillis = 1_000L, sampleRateHz = RATE))
    }

    /** A capture device read through the decorator returns its count with the cue's stretch zeroed. */
    @Test
    fun captureDeviceIsSilentDuringTheCue() {
        var now = 0L
        val window = MicrophoneStartCueWindow(lengthMillis = 300L)
        val device = LoudDevice().silentDuringStartCue(window, RATE) { now }
        val samples = ShortArray(1_600)

        now = 100L
        assertEquals(1_600, device.read(samples))
        assertTrue("capture before the cue is untouched", samples.all { it.toInt() == 1_000 })

        window.open(150L)
        now = 200L
        assertEquals(1_600, device.read(samples))
        assertTrue(samples.take(800).all { it.toInt() == 1_000 })
        assertTrue(samples.drop(800).all { it.toInt() == 0 })

        now = 600L
        assertEquals(1_600, device.read(samples))
        assertTrue("capture after the cue is untouched", samples.all { it.toInt() == 1_000 })
    }

    /** The decorator forwards the device's lifecycle and a failed read unchanged. */
    @Test
    fun decoratedCaptureDeviceKeepsItsLifecycle() {
        val inner = LoudDevice()
        val device = inner.silentDuringStartCue(MicrophoneStartCueWindow().apply { open(0L) }, RATE) { 100L }

        device.start()
        assertTrue(device.recording)
        inner.failReads = true
        assertEquals(-1, device.read(ShortArray(16)))
        device.stop()
        device.release()

        assertEquals(listOf("start", "stop", "release"), inner.calls)
    }

    /** A capture device whose every sample is loud, so silenced samples stand out. */
    private class LoudDevice : ConversationDictationAudioCaptureDevice {
        val calls = mutableListOf<String>()
        var failReads = false
        override val initialized = true
        override var recording = false

        override fun start() {
            recording = true
            calls += "start"
        }

        /** Fills the whole buffer with one loud value, or reports a native read error. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (failReads) return -1
            target.fill(1_000)
            return target.size
        }

        override fun stop() {
            recording = false
            calls += "stop"
        }

        override fun release() {
            calls += "release"
        }
    }

    private companion object {
        const val RATE = 16_000
    }
}
