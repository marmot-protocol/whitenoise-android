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
import java.time.Duration

/** The Android cue follows the phone's sound mode, yields to a screen reader and to a speech service's own sound. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidMicrophoneStartCueTest {
    private val audioManager: AudioManager =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(AudioManager::class.java)
    private val window = MicrophoneStartCueWindow(lengthMillis = 300L)
    private val sounded = mutableListOf<ShortArray>()
    private val cue =
        AndroidMicrophoneStartCue(
            audioManager = audioManager,
            window = window,
            elapsedRealtime = { 1_000L },
            output = { work -> work.run() },
            sound = sounded::add,
        )

    /** Starts every case with an audible system stream and nothing playing. */
    @Before
    fun audibleAndQuiet() {
        audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 5, 0)
        audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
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

    /** With an audible stream the tone is handed to the output once and the capture window opens. */
    @Test
    fun audibleCuePlaysTheToneAndOpensTheCaptureWindow() {
        assertTrue(cue.audibleNow())
        assertTrue(cue.play())

        assertEquals(1, sounded.size)
        assertEquals(MicrophoneStartCueTone.pcm16().toList(), sounded.single().toList())
        val read = ShortArray(1_600) { 9 }
        assertEquals(1_600, window.silence(read, read.size, readEndMillis = 1_200L, sampleRateHz = 16_000))
    }

    /** A muted system stream, as in silent and vibrate mode, plays nothing and leaves capture untouched. */
    @Test
    fun mutedStreamPlaysNothingAndLeavesCaptureAlone() {
        audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)

        assertFalse(cue.audibleNow())
        assertFalse(cue.play())

        assertTrue(sounded.isEmpty())
        assertEquals(0, window.silence(ShortArray(1_600) { 9 }, 1_600, readEndMillis = 1_200L, sampleRateHz = 16_000))
    }

    /** A system stream turned all the way down plays nothing. */
    @Test
    fun zeroVolumePlaysNothing() {
        audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)

        assertFalse(cue.audibleNow())
        assertFalse(cue.play())
        assertTrue(sounded.isEmpty())
    }

    /** While a screen reader speaks the cue stays silent, so the announcement is not covered. */
    @Test
    fun screenReaderSpeechHoldsTheCueBack() {
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SPEECH))

        assertFalse(cue.audibleNow())
        assertFalse(cue.play())
        assertTrue(sounded.isEmpty())
    }

    /** A screen reader's own short sound is not speech, and media that keeps playing is nobody's announcement. */
    @Test
    fun screenReaderSoundsAndMediaDoNotHoldTheCueBack() {
        playing(
            attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SONIFICATION),
            attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC),
        )

        assertTrue(cue.play())
        assertEquals(1, sounded.size)
    }

    /** A sound that starts while the speech service gets ready is that service's start sound, so ours is skipped. */
    @Test
    fun speechServiceStartSoundReplacesTheCue() {
        cue.expectProviderSound()
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()

        assertFalse(cue.play(afterProvider = true))
        assertTrue(sounded.isEmpty())
    }

    /** What was heard belongs to one start: the next session without such a sound gets the cue. */
    @Test
    fun speechServiceStartSoundIsForgottenAfterItsSession() {
        cue.expectProviderSound()
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()
        assertFalse(cue.play(afterProvider = true))

        cue.expectProviderSound()
        assertTrue(cue.play(afterProvider = true))
        assertEquals(1, sounded.size)
    }

    /** A fresh watch forgets what an abandoned start heard. */
    @Test
    fun newWatchForgetsAnAbandonedStart() {
        cue.expectProviderSound()
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()

        cue.expectProviderSound()

        assertTrue(cue.play(afterProvider = true))
    }

    /** Music that was already playing when the service started is the baseline, not a start sound. */
    @Test
    fun audioAlreadyPlayingIsNotAStartSound() {
        val music = attributes(AudioAttributes.USAGE_MEDIA, AudioAttributes.CONTENT_TYPE_MUSIC)
        playing(music)

        cue.expectProviderSound()
        playing(music)

        assertTrue(cue.play(afterProvider = true))
    }

    /** A screen reader's sound during the start is not the speech service's. */
    @Test
    fun screenReaderSoundIsNotAStartSound() {
        cue.expectProviderSound()
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()

        assertTrue(cue.play(afterProvider = true))
    }

    /** A recording that no speech service started ignores what a watch heard. */
    @Test
    fun cueWithoutASpeechServiceIgnoresTheWatch() {
        cue.expectProviderSound()
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()

        assertTrue(cue.play(afterProvider = false))
    }

    /** A watch nobody asked about ends by itself, so a later sound is not counted against the next cue. */
    @Test
    fun abandonedWatchExpires() {
        cue.expectProviderSound()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16))
        playing(attributes(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, AudioAttributes.CONTENT_TYPE_SONIFICATION))
        playing()

        assertTrue(cue.play(afterProvider = true))
    }

    /** A failing output is contained: the cue was asked for and the caller goes on. */
    @Test
    fun failingOutputDoesNotReachTheCaller() {
        val failing =
            AndroidMicrophoneStartCue(
                audioManager = audioManager,
                window = window,
                output = { work -> work.run() },
                sound = { error("no audio track") },
            )

        assertTrue(failing.play())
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
