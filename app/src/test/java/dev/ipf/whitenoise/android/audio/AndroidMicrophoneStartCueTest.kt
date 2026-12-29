package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.RejectedExecutionException

/** The Android cue follows the phone's sound mode, yields to a screen reader and keeps capture silent meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidMicrophoneStartCueTest {
    private val audioManager: AudioManager =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(AudioManager::class.java)
    private val window = MicrophoneStartCueWindow()
    private val sounded = mutableListOf<ShortArray>()
    private val queued = ArrayDeque<Runnable>()
    private var now = 1_000L

    /** What runs while the tone sounds, such as the 200 ms it takes or a second request. */
    private var whileSounding: () -> Unit = { now += 200L }
    private val cue =
        AndroidMicrophoneStartCue(
            audioManager = audioManager,
            window = window,
            elapsedRealtime = { now },
            background = queued::addLast,
            tone = { samples ->
                sounded += samples
                whileSounding()
            },
        )

    /** Starts every case with an audible system stream, an open microphone and nothing playing. */
    @Before
    fun audibleAndQuiet() {
        audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 5, 0)
        audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
        audioManager.isMicrophoneMute = false
        playing()
    }

    /** The cue is a system sound, so the ringer mode governs it without the app reading that mode. */
    @Test
    fun cueIsASystemSonification() {
        val attributes = AndroidMicrophoneStartCue.attributes

        assertEquals(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, attributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SONIFICATION, attributes.contentType)
        assertEquals(AudioManager.STREAM_SYSTEM, attributes.volumeControlStream)
    }

    /** A recorder's cue plays the tone on the caller's thread and returns when it is over. */
    @Test
    fun audibleCuePlaysTheToneBeforeItReturns() {
        assertTrue(cue.audibleNow())
        assertTrue(cue.sound())

        assertEquals(MicrophoneStartCueTone.pcm16().toList(), sounded.single().toList())
        assertEquals(1_200L, now)
        assertTrue("nothing is left for the background thread", queued.isEmpty())
    }

    /** A dictation's cue returns at once and plays from the background thread. */
    @Test
    fun dictationCuePlaysInTheBackground() {
        assertTrue(cue.soundWhileCaptureIsSilenced())
        assertTrue("the caller on Main never plays the tone itself", sounded.isEmpty())

        queued.removeFirst().run()

        assertEquals(1, sounded.size)
    }

    /** Capture is silenced from the request until the tone is over, also when the output thread starts late. */
    @Test
    fun captureStaysSilencedUntilALateCueIsOver() {
        assertTrue(cue.soundWhileCaptureIsSilenced())

        // The background thread is stalled for 600 ms. Every read meanwhile is silence.
        now = 1_600L
        assertEquals(1_600, silencedOfAReadEndingAt(1_600L))

        queued.removeFirst().run()

        // The tone took until 1800 ms. A read up to then is silence, a read well after it is kept.
        assertEquals(1_800L, now)
        assertEquals(1_600, silencedOfAReadEndingAt(1_800L))
        assertEquals(0, silencedOfAReadEndingAt(2_000L))
    }

    /** A cue asked for while another still sounds is dropped, so it can never play after its capture resumed. */
    @Test
    fun cueAskedForWhileAnotherSoundsIsDropped() {
        var second: Boolean? = null
        var secondInBackground: Boolean? = null
        whileSounding = {
            second = cue.sound()
            secondInBackground = cue.soundWhileCaptureIsSilenced()
        }

        assertTrue(cue.sound())

        assertEquals(false, second)
        assertEquals(false, secondInBackground)
        assertEquals(1, sounded.size)
        assertTrue(queued.isEmpty())
    }

    /** A dictation cue that is still waiting for its thread also keeps a second cue out. */
    @Test
    fun cueAskedForWhileAnotherWaitsIsDropped() {
        assertTrue(cue.soundWhileCaptureIsSilenced())

        assertTrue("the phone's sound mode has not changed", cue.audibleNow())
        assertFalse(cue.sound())
        assertFalse(cue.soundWhileCaptureIsSilenced())

        assertEquals(1, queued.size)
    }

    /** When a cue is over the next one plays again, for a recorder and for a dictation. */
    @Test
    fun nextCuePlaysAfterTheFirstIsOver() {
        assertTrue(cue.sound())
        assertTrue(cue.soundWhileCaptureIsSilenced())
        queued.removeFirst().run()
        assertTrue(cue.sound())

        assertEquals(3, sounded.size)
    }

    /** A muted system stream, as in silent and vibrate mode, plays nothing and leaves capture untouched. */
    @Test
    fun mutedStreamPlaysNothingAndLeavesCaptureAlone() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)

        assertFalse(cue.audibleNow())
        assertFalse(cue.sound())
        assertFalse(cue.soundWhileCaptureIsSilenced())

        assertTrue(sounded.isEmpty())
        assertTrue(queued.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(1_200L))
    }

    /** A system stream turned all the way down plays nothing. */
    @Test
    fun zeroVolumePlaysNothing() {
        audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)

        assertFalse(cue.audibleNow())
        assertFalse(cue.sound())
        assertTrue(sounded.isEmpty())
    }

    /** With microphone access turned off nothing is listening, so nothing says it is. */
    @Test
    fun mutedMicrophonePlaysNothing() {
        audioManager.isMicrophoneMute = true

        assertFalse(cue.audibleNow())
        assertFalse(cue.sound())
        assertFalse(cue.soundWhileCaptureIsSilenced())
        assertTrue(sounded.isEmpty())
    }

    /** While a screen reader speaks the cue stays silent, so the announcement is not covered. */
    @Test
    fun screenReaderSpeechHoldsTheCueBack() {
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SPEECH))

        assertFalse(cue.audibleNow())
        assertFalse(cue.sound())
        assertFalse(cue.soundWhileCaptureIsSilenced())
        assertTrue(sounded.isEmpty())
    }

    /** A screen reader's own short sound is not speech, and media that keeps playing is nobody's announcement. */
    @Test
    fun screenReaderSoundsAndMediaDoNotHoldTheCueBack() {
        playing(
            attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC),
        )

        assertTrue(cue.sound())
        assertEquals(1, sounded.size)
    }

    /** A failing output is contained: the caller goes on, capture is released and the next cue can play. */
    @Test
    fun failingOutputIsContained() {
        whileSounding = { error("no audio track") }

        assertTrue(cue.sound())
        assertTrue(cue.soundWhileCaptureIsSilenced())
        queued.removeFirst().run()

        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        whileSounding = {}
        assertTrue(cue.sound())
    }

    /** A background thread that refuses the work plays nothing and silences nothing. */
    @Test
    fun refusedBackgroundWorkPlaysNothing() {
        val refusing =
            AndroidMicrophoneStartCue(
                audioManager = audioManager,
                window = window,
                elapsedRealtime = { now },
                background = { throw RejectedExecutionException() },
                tone = sounded::add,
            )

        assertFalse(refusing.soundWhileCaptureIsSilenced())

        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        assertTrue("the cue is free again", refusing.sound())
    }

    /** How many samples of a 100 ms read that ends at [readEndMillis] the capture window silences. */
    private fun silencedOfAReadEndingAt(readEndMillis: Long): Int {
        val read = ShortArray(1_600) { 9 }
        return window.silence(read, read.size, readEndMillis, sampleRateHz = 16_000)
    }

    /** Reports [players] as the active players and tells every registered playback callback. */
    private fun playing(vararg players: AudioAttributes) {
        shadowOf(audioManager).setActivePlaybackConfigurationsFor(players.toList(), true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Attributes with the given [usage] and [contentType]. */
    private fun attributes(
        usage: Int,
        contentType: Int,
    ): AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
}
