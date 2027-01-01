package dev.ipf.whitenoise.android.audio

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.sandbox.fallbackPresentationLatencyMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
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
    private var spokenFeedbackOn = false

    /** What runs while the cue's admission checks are made, such as a slow accessibility query. */
    private var whileAdmitting: () -> Unit = {}
    private val cue =
        AndroidMicrophoneStartCue(
            audioManager = audioManager,
            spokenFeedbackOn = {
                whileAdmitting()
                spokenFeedbackOn
            },
            window = window,
            elapsedRealtime = { now },
            background = queued::addLast,
            tone = { samples, run ->
                runs += run
                if (run.startIfAllowed(play = { sounded += samples }, cutOff = {})) whileSounding()
            },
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

    /** The cue returns at once and plays the synthesized tone from the background thread. */
    @Test
    fun cuePlaysTheToneInTheBackground() {
        assertNotNull(cue.start())
        assertTrue("the caller on Main never plays the tone itself", sounded.isEmpty())

        queued.removeFirst().run()

        assertEquals(MicrophoneStartCueTone.pcm16().toList(), sounded.single().toList())
    }

    /**
     * Capture is silenced from the moment the tone starts until it is over. What was recorded while the cue still
     * waited for its thread is kept.
     */
    @Test
    fun captureIsSilencedFromTheTonesStartUntilItIsOver() {
        assertNotNull(cue.start())

        // The background thread starts 200 ms late, inside the bound. A read before that keeps its samples.
        now = 1_200L
        assertEquals(0, silencedOfAReadEndingAt(1_200L))

        queued.removeFirst().run()

        // The tone took until 1400 ms. A read up to then is silence, a read well after it is kept.
        assertEquals(1_400L, now)
        assertEquals(1_600, silencedOfAReadEndingAt(1_400L))
        assertEquals(0, silencedOfAReadEndingAt(1_600L))
    }

    /**
     * A cue whose thread comes too late is dropped: it plays nothing, and no sample recorded while it waited or
     * after it was dropped is replaced with silence.
     */
    @Test
    fun cueThatCannotStartInTimeIsDropped() {
        assertNotNull(cue.start())

        now = 1_000L + AndroidMicrophoneStartCue.START_BOUND_MILLIS + 1L
        assertEquals("a read before the overdue task ran", 0, silencedOfAReadEndingAt(now))
        queued.removeFirst().run()

        assertTrue(sounded.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(now))
        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        assertNotNull("the next cue can play", cue.start())
    }

    /** The bound counts from the request, so admission checks that take longer than it drop the cue, not extend it. */
    @Test
    fun slowAdmissionChecksDoNotExtendTheStartBound() {
        whileAdmitting = { now += AndroidMicrophoneStartCue.START_BOUND_MILLIS + 1L }

        assertNotNull(cue.start())
        queued.removeFirst().run()

        assertTrue("a cue past its bound never sounds", sounded.isEmpty())
    }

    /**
     * One deadline runs from the moment listening began through the platform's microphone-access check to the final
     * start. A check that uses it up drops the cue: nothing sounds and the capture keeps every sample.
     */
    @Test
    fun slowMicrophoneAccessCheckDropsTheCueAndSilencesNothing() {
        val listeningAt = now

        val stop =
            startListeningCue(
                listeningAtElapsedMillis = listeningAt,
                access = {
                    now += AndroidMicrophoneStartCue.START_BOUND_MILLIS + 1L
                    ConversationDictationMicrophoneAccess.Granted
                },
                cue = cue,
            )
        while (queued.isNotEmpty()) queued.removeFirst().run()

        assertTrue("a cue past the deadline from listening never sounds", sounded.isEmpty())
        assertEquals("and capture keeps its samples", 0, silencedOfAReadEndingAt(now))
        assertEquals(0, silencedOfAReadEndingAt(now + 200L))
        stop?.invoke()
    }

    /** A microphone-access check within the deadline from listening leaves the cue to play. */
    @Test
    fun quickMicrophoneAccessCheckLetsTheCuePlay() {
        val stop =
            startListeningCue(
                listeningAtElapsedMillis = now,
                access = { ConversationDictationMicrophoneAccess.Granted },
                cue = cue,
            )
        queued.removeFirst().run()

        assertNotNull(stop)
        assertEquals(1, sounded.size)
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
        val run = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now })

        assertTrue(run.mayStart())
        now = 1_251L

        assertTrue(!run.mayStart())
        assertTrue("it was not stopped, only late", !run.stopped())
    }

    /** The final start refuses a cue whose bound has passed, and a later stop finds nothing to cut off. */
    @Test
    fun finalStartRefusesACueAfterTheBound() {
        val events = mutableListOf<String>()
        val run = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now }) { events += "silenced" }
        now = 1_251L

        assertFalse(run.startIfAllowed(play = { events += "played" }, cutOff = { events += "cut off" }))
        run.stop()

        assertTrue(events.isEmpty())
        assertFalse(run.started())
    }

    /**
     * The player's own limits fit inside the longest capture stretch, which opens when the tone starts, so a cue
     * that sounds is covered to its end however slowly the mixer takes it and the output presents it. The time
     * given to the output is longer than the latency assumed for any route.
     */
    @Test
    fun playerLimitsFitInsideTheCaptureStretch() {
        val longestCue =
            AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS +
                AndroidMicrophoneStartCue.PRESENTATION_LIMIT_MILLIS +
                AndroidMicrophoneStartCue.OUTPUT_TAIL_MILLIS
        val slowestRoute =
            listOf(null, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
                .maxOf(::fallbackPresentationLatencyMs)

        assertTrue(longestCue < MicrophoneStartCueWindow.LONGEST_MILLIS)
        assertTrue(MicrophoneStartCueTone.DURATION_MILLIS < AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS)
        assertTrue(slowestRoute < AndroidMicrophoneStartCue.PRESENTATION_LIMIT_MILLIS)
    }

    /** A stopped cue refuses the final start: nothing is played and nothing is kept to cut off. */
    @Test
    fun stoppedRunRefusesTheFinalStart() {
        val run = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now })
        val events = mutableListOf<String>()

        run.stop()

        assertFalse(run.startIfAllowed(play = { events += "played" }, cutOff = { events += "cut off" }))
        assertTrue(events.isEmpty())
    }

    /**
     * A stop that arrives while the tone is being started waits for that start and then cuts the tone off before
     * it returns, so the microphone is never handed on while a cue could still begin.
     */
    @Test
    fun stopDuringTheFinalStartCutsTheToneOffBeforeItReturns() {
        val run = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now })
        val events = Collections.synchronizedList(mutableListOf<String>())
        val starting = CountDownLatch(1)
        val stopper =
            Thread {
                starting.await()
                run.stop()
                events += "stop returned"
            }
        stopper.start()

        val started =
            run.startIfAllowed(
                play = {
                    starting.countDown()
                    // The stop is asked for now and has to wait at the run's lock until the tone was started.
                    val giveUpAt = System.nanoTime() + WAIT_NANOS
                    val waiting = { stopper.state != Thread.State.BLOCKED && stopper.isAlive }
                    while (waiting() && System.nanoTime() < giveUpAt) Thread.yield()
                    events += "played"
                },
                cutOff = { events += "cut off" },
            )
        stopper.join(WAIT_MILLIS)

        assertTrue(started)
        assertEquals(listOf("played", "cut off", "stop returned"), events.toList())
        assertTrue(run.stopped())
    }

    /** A stop after the player gave its output back cuts nothing off, and a second stop cuts nothing off twice. */
    @Test
    fun stopCutsASoundingToneOffOnceAndNothingAfterItEnded() {
        var cuts = 0
        val sounding = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now })
        assertTrue(sounding.startIfAllowed(play = {}, cutOff = { cuts += 1 }))
        sounding.stop()
        sounding.stop()
        assertEquals(1, cuts)

        val ended = MicrophoneStartCueRun(startByMillis = 1_250L, elapsedRealtime = { now })
        assertTrue(ended.startIfAllowed(play = {}, cutOff = { cuts += 1 }))
        ended.ended()
        ended.stop()
        assertEquals(1, cuts)
    }

    /** Until the mixer has taken the whole tone nothing counts as presented, whatever the output reports. */
    @Test
    fun toneTheMixerHasNotTakenIsNotPresented() {
        assertFalse(presented(output(stampFrame = TONE_FRAMES.toLong(), sinceMixerTookAllMillis = null)))
        assertFalse(presented(output(stampFrame = null, sinceMixerTookAllMillis = null)))
    }

    /**
     * The output's timestamp says which frame is presented when. An output that plays late has not presented the
     * tone when the mixer has taken it all, and has once its delay passed.
     */
    @Test
    fun presentationFollowsTheOutputsTimestamp() {
        // The output presented the tone's first frame at STAMP, so its last one follows 80 ms later.
        assertFalse(presented(output(stampFrame = 0L, nowNanos = STAMP + 79_000_000L)))
        assertTrue(presented(output(stampFrame = 0L, nowNanos = STAMP + 80_000_000L)))
    }

    /** A timestamp that lies ahead says its frame will be presented then, not that it already was. */
    @Test
    fun timestampFromTheFutureIsNotPresentedYet() {
        val lastFrame = TONE_FRAMES.toLong()

        assertFalse(presented(output(stampFrame = lastFrame, nowNanos = STAMP - 20_000_000L)))
        assertTrue(presented(output(stampFrame = lastFrame, nowNanos = STAMP)))
    }

    /**
     * An output that gives no timestamp is given the wait its route is assumed to need, counted from the moment the
     * mixer took the last frame: short for the phone's speaker and long for a route that is not known.
     */
    @Test
    fun outputWithoutATimestampIsGivenItsRoutesLatency() {
        val local = fallbackPresentationLatencyMs(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val unknown = fallbackPresentationLatencyMs(null)

        assertFalse(presented(output(stampFrame = null, sinceMixerTookAllMillis = local - 1L), local))
        assertTrue(presented(output(stampFrame = null, sinceMixerTookAllMillis = local), local))
        assertFalse(presented(output(stampFrame = null, sinceMixerTookAllMillis = local), unknown))
        assertTrue(presented(output(stampFrame = null, sinceMixerTookAllMillis = unknown), unknown))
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

    /**
     * With a screen reader turned on no cue plays, also while it says nothing: its announcement of the new status
     * can begin right after.
     */
    @Test
    fun screenReaderThatIsOnHoldsTheCueBackWhileItIsQuiet() {
        spokenFeedbackOn = true

        assertNull(cue.start())
        assertTrue(queued.isEmpty())
        assertEquals(0, silencedOfAReadEndingAt(1_200L))
    }

    /** The app's own check finds an enabled service that speaks, and finds none when none is enabled. */
    @Test
    fun enabledSpeakingServiceIsFound() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val accessibility = shadowOf(context.getSystemService(AccessibilityManager::class.java))
        assertFalse(context.spokenFeedbackServiceOn())

        val speaking = AccessibilityServiceInfo().apply { feedbackType = AccessibilityServiceInfo.FEEDBACK_SPOKEN }
        accessibility.setEnabledAccessibilityServiceList(listOf(speaking))

        assertTrue(context.spokenFeedbackServiceOn())
    }

    /** While accessibility speech plays the cue stays silent, so the announcement is not covered. */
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

    /** Whether [output] counts as having presented the whole tone on a route with [routeLatencyMillis]. */
    private fun presented(
        output: MicrophoneStartCueOutput,
        routeLatencyMillis: Long = 0L,
    ): Boolean {
        val rate = MicrophoneStartCueTone.SAMPLE_RATE_HZ
        return AndroidMicrophoneStartCue.presented(output, TONE_FRAMES, rate, routeLatencyMillis)
    }

    /** An output report whose mixer has just taken the whole tone unless [sinceMixerTookAllMillis] says otherwise. */
    private fun output(
        stampFrame: Long?,
        sinceMixerTookAllMillis: Long? = 0L,
        nowNanos: Long = STAMP,
    ) = MicrophoneStartCueOutput(sinceMixerTookAllMillis, stampFrame, STAMP, nowNanos)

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

    private companion object {
        /** The tone's length in frames: 80 ms at 48 kHz. */
        const val TONE_FRAMES = 3_840
        const val STAMP = 5_000_000_000L
        const val WAIT_MILLIS = 5_000L
        const val WAIT_NANOS = 5_000_000_000L
    }
}
