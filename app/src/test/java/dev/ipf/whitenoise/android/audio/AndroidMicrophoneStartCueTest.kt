package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.RejectedExecutionException

/**
 * The Android cue follows the phone's sound mode, yields to a screen reader, keeps capture silent while it sounds,
 * and never sounds late or after it was stopped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidMicrophoneStartCueTest {
    private val audioManager: AudioManager =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(AudioManager::class.java)
    private val window = MicrophoneStartCueWindow()
    private val sounded = mutableListOf<ShortArray>()
    private val runs = mutableListOf<MicrophoneStartCueRun>()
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
            tone = { samples, run ->
                sounded += samples
                runs += run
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

    /** The cue returns at once and plays the synthesized tone from the background thread. */
    @Test
    fun cuePlaysTheToneInTheBackground() {
        assertNotNull(cue.start())
        assertTrue("the caller on Main never plays the tone itself", sounded.isEmpty())

        queued.removeFirst().run()

        assertEquals(MicrophoneStartCueTone.pcm16().toList(), sounded.single().toList())
    }

    /** Capture is silenced from the request until the tone is over, also when the output thread starts a bit late. */
    @Test
    fun captureStaysSilencedUntilTheCueIsOver() {
        assertNotNull(cue.start())

        // The background thread starts 200 ms late, inside the bound. Every read meanwhile is silence.
        now = 1_200L
        assertEquals(1_600, silencedOfAReadEndingAt(1_200L))

        queued.removeFirst().run()

        // The tone took until 1400 ms. A read up to then is silence, a read well after it is kept.
        assertEquals(1_400L, now)
        assertEquals(1_600, silencedOfAReadEndingAt(1_400L))
        assertEquals(0, silencedOfAReadEndingAt(1_600L))
    }

    /** A cue whose thread comes too late is dropped: it plays nothing and gives the capture back at once. */
    @Test
    fun cueThatCannotStartInTimeIsDropped() {
        assertNotNull(cue.start())

        now = 1_000L + AndroidMicrophoneStartCue.START_BOUND_MILLIS + 1L
        queued.removeFirst().run()

        assertTrue(sounded.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        assertNotNull("the next cue can play", cue.start())
    }

    /** A cue that starts exactly at the bound still plays. */
    @Test
    fun cueAtTheBoundStillPlays() {
        assertNotNull(cue.start())

        now = 1_000L + AndroidMicrophoneStartCue.START_BOUND_MILLIS
        queued.removeFirst().run()

        assertEquals(1, sounded.size)
    }

    /** A cue stopped before its thread ran never sounds, so it cannot play into whatever records next. */
    @Test
    fun cueStoppedBeforeItStartedNeverSounds() {
        val stop = requireNotNull(cue.start())

        stop()
        queued.removeFirst().run()

        assertTrue(sounded.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
    }

    /** A cue stopped while it sounds is told so, which is what cuts the tone off. */
    @Test
    fun cueStoppedWhileItSoundsIsTold() {
        val stop = requireNotNull(cue.start())
        var stoppedBefore: Boolean? = null
        whileSounding = {
            stoppedBefore = runs.single().stopped()
            stop()
        }

        queued.removeFirst().run()

        assertEquals(false, stoppedBefore)
        assertTrue(runs.single().stopped())
    }

    /** A tone that takes time to build may no longer start once the bound has passed. */
    @Test
    fun runRefusesAStartAfterTheBound() {
        val run = MicrophoneStartCueRun(startByMillis = 1_250L) { now }

        assertTrue(run.mayStart())
        now = 1_251L

        assertTrue(!run.mayStart())
        assertTrue("it was not stopped, only late", !run.stopped())
    }

    /**
     * The player's own limits fit inside the longest capture stretch, so a cue that sounds is covered to its end
     * however slowly it starts and plays.
     */
    @Test
    fun playerLimitsFitInsideTheCaptureStretch() {
        val longestCue =
            AndroidMicrophoneStartCue.START_BOUND_MILLIS +
                AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS +
                AndroidMicrophoneStartCue.OUTPUT_TAIL_MILLIS

        assertTrue(longestCue < MicrophoneStartCueWindow.LONGEST_MILLIS)
        assertTrue(MicrophoneStartCueTone.DURATION_MILLIS < AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS)
    }

    /**
     * The output's timestamp says which frame was presented when. An output that plays 100 ms late has not presented
     * the tone when the mixer has taken it all, and has once that delay passed.
     */
    @Test
    fun presentationFollowsTheOutputsTimestamp() {
        val tone = MicrophoneStartCueTone.pcm16().size.toLong()
        val rate = MicrophoneStartCueTone.SAMPLE_RATE_HZ
        val stampNanos = 5_000_000_000L

        assertEquals(0L, AndroidMicrophoneStartCue.presentedFrame(0L, stampNanos, stampNanos, rate))
        assertEquals(480L, AndroidMicrophoneStartCue.presentedFrame(0L, stampNanos, stampNanos + 10_000_000L, rate))
        assertTrue(AndroidMicrophoneStartCue.presentedFrame(0L, stampNanos, stampNanos + 79_000_000L, rate) < tone)
        assertTrue(AndroidMicrophoneStartCue.presentedFrame(0L, stampNanos, stampNanos + 80_000_000L, rate) >= tone)
        assertEquals("a stamp from the future", 240L, AndroidMicrophoneStartCue.presentedFrame(240L, 9L, 5L, rate))
    }

    /** A cue asked for while another still sounds is dropped. */
    @Test
    fun cueAskedForWhileAnotherSoundsIsDropped() {
        var second: (() -> Unit)? = {}
        whileSounding = { second = cue.start() }

        assertNotNull(cue.start())
        queued.removeFirst().run()

        assertNull(second)
        assertEquals(1, sounded.size)
        assertTrue(queued.isEmpty())
    }

    /** A cue that is still waiting for its thread also keeps a second cue out. */
    @Test
    fun cueAskedForWhileAnotherWaitsIsDropped() {
        assertNotNull(cue.start())

        assertNull(cue.start())

        assertEquals(1, queued.size)
    }

    /** When a cue is over the next one plays again. */
    @Test
    fun nextCuePlaysAfterTheFirstIsOver() {
        assertNotNull(cue.start())
        queued.removeFirst().run()
        assertNotNull(cue.start())
        queued.removeFirst().run()

        assertEquals(2, sounded.size)
    }

    /** A muted system stream, as in silent and vibrate mode, plays nothing and leaves capture untouched. */
    @Test
    fun mutedStreamPlaysNothingAndLeavesCaptureAlone() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)

        assertNull(cue.start())

        assertTrue(queued.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(1_200L))
    }

    /** A system stream turned all the way down plays nothing. */
    @Test
    fun zeroVolumePlaysNothing() {
        audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)

        assertNull(cue.start())
        assertTrue(queued.isEmpty())
    }

    /** With microphone access turned off nothing is listening, so nothing says it is. */
    @Test
    fun mutedMicrophonePlaysNothing() {
        audioManager.isMicrophoneMute = true

        assertNull(cue.start())
        assertTrue(queued.isEmpty())
    }

    /** While a screen reader speaks the cue stays silent, so the announcement is not covered. */
    @Test
    fun screenReaderSpeechHoldsTheCueBack() {
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SPEECH))

        assertNull(cue.start())
        assertTrue(queued.isEmpty())
    }

    /** A screen reader's own short sound is not speech, and media that keeps playing is nobody's announcement. */
    @Test
    fun screenReaderSoundsAndMediaDoNotHoldTheCueBack() {
        playing(
            attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC),
        )

        assertNotNull(cue.start())
        queued.removeFirst().run()

        assertEquals(1, sounded.size)
    }

    /** A failing output is contained: capture is released and the next cue can play. */
    @Test
    fun failingOutputIsContained() {
        whileSounding = { error("no audio track") }

        assertNotNull(cue.start())
        queued.removeFirst().run()

        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        assertNotNull(cue.start())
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
                tone = { samples, _ -> sounded += samples },
            )

        assertNull(refusing.start())

        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        assertTrue(sounded.isEmpty())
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
