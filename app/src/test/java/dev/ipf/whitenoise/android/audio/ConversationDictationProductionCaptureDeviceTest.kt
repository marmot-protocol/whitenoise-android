package dev.ipf.whitenoise.android.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** The capture device production dictation reads from hands on silence while the start cue sounds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationProductionCaptureDeviceTest {
    /** Leaves the next test with Robolectric's default silent recorder. */
    @After
    fun defaultRecorder() {
        ShadowAudioRecord.clearSource()
    }

    /**
     * Android's recorder is read through the cue's silencing in production: a read before the cue keeps its
     * samples, a read while the shared stretch is open is silence, and a read well after the cue keeps them again.
     */
    @Test
    fun productionCaptureIsSilentOnlyWhileTheCueSounds() {
        ShadowAudioRecord.setSourceProvider { LoudSource }
        val recorder =
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                CALLER_AUDIO_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                READ_SAMPLES * Short.SIZE_BYTES,
            )
        val device = productionCaptureDevice(recorder)
        assertTrue(device.initialized)
        device.start()

        assertEquals("before the cue", READ_SAMPLES, loudSamplesOfARead(device))

        microphoneStartCueWindow.open(SystemClock.elapsedRealtime())
        ShadowSystemClock.advanceBy(Duration.ofMillis(READ_MILLIS))
        assertEquals("while the cue sounds", 0, loudSamplesOfARead(device))

        microphoneStartCueWindow.close(SystemClock.elapsedRealtime())
        ShadowSystemClock.advanceBy(Duration.ofMillis(5 * READ_MILLIS))
        assertEquals("after the cue", READ_SAMPLES, loudSamplesOfARead(device))

        device.stop()
        device.release()
    }

    /** Reads 100 ms from [device] and counts the samples that still carry the recorder's signal. */
    private fun loudSamplesOfARead(device: ConversationDictationAudioCaptureDevice): Int {
        val target = ShortArray(READ_SAMPLES)
        assertEquals(READ_SAMPLES, device.read(target, waitForSamples = true))
        return target.count { it == LOUD }
    }

    /** A recorder source that fills every read with one loud sample value. */
    private object LoudSource : ShadowAudioRecord.AudioRecordSource {
        /** Fills the asked part of [shortArray] and reports it all as read. */
        override fun readInShortArray(
            shortArray: ShortArray,
            offsetInShorts: Int,
            sizeInShorts: Int,
            isBlocking: Boolean,
        ): Int {
            shortArray.fill(LOUD, offsetInShorts, offsetInShorts + sizeInShorts)
            return sizeInShorts
        }
    }

    private companion object {
        const val READ_MILLIS = 100L
        const val READ_SAMPLES = 1_600
        const val LOUD: Short = 9_000
    }
}
