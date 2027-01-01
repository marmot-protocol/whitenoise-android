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

    /** Before any cue was played nothing is silenced. */
    @Test
    fun windowThatNeverOpenedSilencesNothing() {
        val samples = ShortArray(1_600) { 1_000 }

        val silenced = MicrophoneStartCueWindow().silence(samples, samples.size, 5_000L, RATE)

        assertEquals(0, silenced)
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** A read that ends before the cue keeps every sample, so words spoken while starting survive. */
    @Test
    fun readBeforeTheWindowKeepsItsSamples() {
        val window = closedWindow()
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(0, window.silence(samples, samples.size, readEndMillis = 1_000L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** A read that straddles the cue's start loses only the samples from the cue onwards. */
    @Test
    fun readAcrossTheWindowStartLosesOnlyItsLaterPart() {
        val window = closedWindow()
        val samples = ShortArray(1_600) { 1_000 }

        // The read covers 960 to 1060 ms, so its last 60 ms are inside the window.
        assertEquals(960, window.silence(samples, samples.size, readEndMillis = 1_060L, sampleRateHz = RATE))
        assertTrue(samples.take(640).all { it.toInt() == 1_000 })
        assertTrue(samples.drop(640).all { it.toInt() == 0 })
    }

    /** A read wholly inside the window is silence. */
    @Test
    fun readInsideTheWindowIsSilenced() {
        val window = closedWindow()
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(1_600, window.silence(samples, samples.size, readEndMillis = 1_200L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 0 })
    }

    /** A read that straddles the window's end keeps the samples after it and after the microphone's own delay. */
    @Test
    fun readAcrossTheWindowEndKeepsItsLaterPart() {
        val window = closedWindow()
        val samples = ShortArray(1_600) { 1_000 }

        // The read covers 1250 to 1350 ms. The cue ended at 1250 ms, and 50 ms more are taken for the input delay.
        assertEquals(800, window.silence(samples, samples.size, readEndMillis = 1_350L, sampleRateHz = RATE))
        assertTrue(samples.take(800).all { it.toInt() == 0 })
        assertTrue(samples.drop(800).all { it.toInt() == 1_000 })
    }

    /** A read after the window keeps every sample, and only the counted part of a short read is touched. */
    @Test
    fun readAfterTheWindowKeepsItsSamples() {
        val window = closedWindow()
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(0, window.silence(samples, 800, readEndMillis = 1_400L, sampleRateHz = RATE))
        assertEquals(0, window.silence(samples, 0, readEndMillis = 1_100L, sampleRateHz = RATE))
        assertEquals(0, window.silence(samples, -1, readEndMillis = 1_100L, sampleRateHz = RATE))
        assertTrue(samples.all { it.toInt() == 1_000 })
    }

    /** While the cue has not reported its end, every read is silenced, however late the output started. */
    @Test
    fun windowStaysOpenUntilTheCueEnds() {
        val window = MicrophoneStartCueWindow().apply { open(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(1_600, window.silence(samples, samples.size, readEndMillis = 1_700L, sampleRateHz = RATE))

        window.close(1_750L)
        samples.fill(1_000)
        assertEquals(0, window.silence(samples, samples.size, readEndMillis = 1_900L, sampleRateHz = RATE))
    }

    /** A cue that never reports its end cannot silence a whole dictation: the window ends by itself. */
    @Test
    fun windowThatIsNeverClosedEndsByItself() {
        val window = MicrophoneStartCueWindow().apply { open(0L) }
        val samples = ShortArray(RATE * 2) { 1_000 }
        val longest = MicrophoneStartCueWindow.LONGEST_MILLIS + MicrophoneStartCueWindow.INPUT_DELAY_ALLOWANCE_MILLIS

        // Two seconds of audio from 0 ms: only the longest window plus the input delay is silenced.
        val silenced = window.silence(samples, samples.size, readEndMillis = 2_000L, sampleRateHz = RATE)

        assertEquals((longest * RATE / 1_000L).toInt(), silenced)
    }

    /** A late or repeated end report neither lengthens the window past its limit nor moves it before its start. */
    @Test
    fun endReportIsKeptInsideTheWindow() {
        val late = MicrophoneStartCueWindow().apply { open(0L) }
        late.close(5_000L)
        val early = MicrophoneStartCueWindow().apply { open(1_000L) }
        early.close(500L)
        val samples = ShortArray(RATE * 2) { 1_000 }

        assertEquals(16_800, late.silence(samples, samples.size, readEndMillis = 2_000L, sampleRateHz = RATE))
        samples.fill(1_000)
        // The window is 1000 to 1000 ms, which with the input delay silences 50 ms of a read from 0 to 2000 ms.
        assertEquals(800, early.silence(samples, samples.size, readEndMillis = 2_000L, sampleRateHz = RATE))
    }

    /** An end report without a cue is ignored. */
    @Test
    fun endReportWithoutACueChangesNothing() {
        val window = MicrophoneStartCueWindow().apply { close(1_000L) }
        val samples = ShortArray(1_600) { 1_000 }

        assertEquals(0, window.silence(samples, samples.size, readEndMillis = 1_000L, sampleRateHz = RATE))
    }

    /** A capture device read through the decorator returns its count with the cue's stretch zeroed. */
    @Test
    fun captureDeviceIsSilentDuringTheCue() {
        var now = 0L
        val window = MicrophoneStartCueWindow()
        val device = LoudDevice().silentDuringStartCue(window, RATE) { now }
        val samples = ShortArray(1_600)

        now = 100L
        assertEquals(1_600, device.read(samples))
        assertTrue("capture before the cue is untouched", samples.all { it.toInt() == 1_000 })

        window.open(150L)
        window.close(400L)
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

        /** Records the call and starts recording. */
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

        /** Records the call and stops recording. */
        override fun stop() {
            recording = false
            calls += "stop"
        }

        /** Records the call. */
        override fun release() {
            calls += "release"
        }
    }

    /** A window for a cue asked for at 1000 ms that left the speaker at 1250 ms. */
    private fun closedWindow() =
        MicrophoneStartCueWindow().apply {
            open(1_000L)
            close(1_250L)
        }

    private companion object {
        const val RATE = 16_000
    }
}
