package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.ephemeralTestReference
import dev.ipf.whitenoise.android.media.setEphemeralPlaybackAppBackgrounded
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Transcribe button beside a received voice note while in-app dictation is active (#6293). Every test taps the
 * button itself. A started recognition is held at its first step, so it is known to be running until the test ends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class VoiceTranscriptionDictationButtonTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val speech = HeldSpeechLookup(ApplicationProvider.getApplicationContext())
    private var dictating by mutableStateOf(true)

    /** How many of the message's recordings, counted from the last, still download. */
    private var downloading by mutableStateOf(0)
    private val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts { dictating }, "alice", automatic = true)
    private val toggle = AudioTranscriptionToggleState(MESSAGE)

    /** Lets recordings be prepared, as they are while the app is open. */
    @Before
    fun setUp() = setEphemeralPlaybackAppBackgrounded(false)

    /** Lets held recognitions end and removes the recordings. */
    @After
    fun tearDown() {
        speech.release()
        sweepEphemeralPlaybackPlaintext(speech.cacheDir, retireHeld = true)
        EphemeralPlaybackStore.forgetUnder(speech.cacheDir)
    }

    /** A tap on the button of a waiting voice note starts its recognition at once, while dictation continues. */
    @Test
    fun aTapWhileItWaitsStartsTheRecognition() {
        show()
        assertEquals("dictation holds the automatic attempt back", 0, speech.recognitions.get())

        button().performClick()
        awaitRecognitions(1)
        assertTrue("dictation is still active", dictating)
        assertTrue(scope.requestedExplicitly(MESSAGE))
        button().assertIsOn()
    }

    /** After a tap has asked for the transcript, the next one cancels it, also for when dictation ends. */
    @Test
    fun aSecondTapCancelsTheRequest() {
        show()
        button().performClick()
        awaitRecognitions(1)

        button().performClick().assertIsOff()
        assertNothingRunsAfterDictation(started = 1)
    }

    /** A recognition that is really running is still turned off by a tap, although dictation started meanwhile. */
    @Test
    fun aTapDuringARunningAutomaticRecognitionTurnsItOff() {
        dictating = false
        show()
        awaitRecognitions(1)
        dictate(true)

        button().assertIsOn().performClick().assertIsOff()
        assertNothingRunsAfterDictation(started = 1)
    }

    /**
     * One button serves the whole message. While a recording still waits, a tap starts it and the transcripts that
     * are already finished stay in view. The next tap hides them all.
     */
    @Test
    fun aTapStartsTheWaitingRecordingAndKeepsTheFinishedTranscript() {
        scope.storeResult(recording(0), AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, FINISHED))
        show(recordings = 2)
        composeRule.onNodeWithText(FINISHED).assertExists()

        button().assertIsOff().performClick()
        awaitRecognitions(1)
        composeRule.onNodeWithText(FINISHED).assertExists()

        button().assertIsOn().performClick().assertIsOff()
        composeRule.onNodeWithText(FINISHED).assertDoesNotExist()
        assertNothingRunsAfterDictation(started = 1)
    }

    /** While one recording of the message is really running, a tap cancels it and the one that waits behind it. */
    @Test
    fun aTapCancelsAMessageWithARunningAndAWaitingRecording() {
        dictating = false
        show(recordings = 2)
        awaitRecognitions(1)
        dictate(true)

        button().assertIsOn().performClick().assertIsOff()
        assertNothingRunsAfterDictation(started = 1)
    }

    /** A note queued behind another message's recognition also cannot start during dictation, so a tap asks for it. */
    @Test
    fun aTapAsksForANoteQueuedBehindAnotherMessage() {
        dictating = false
        assertTrue(scope.transcripts.gate.tryLock())
        show()
        button().assertIsOn()
        dictate(true)

        button().assertIsOff().performClick().assertIsOn()
        scope.transcripts.gate.unlock()
        awaitRecognitions(1)
        assertTrue("dictation is still active", dictating)
    }

    /** A note that arrives during dictation never shows the button as on, not even for the first frames. */
    @Test
    fun theButtonIsOffFromTheFirstFrame() {
        composeRule.mainClock.autoAdvance = false
        show()
        var frames = 0
        repeat(FIRST_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            if (composeRule.onAllNodesWithTag(AUDIO_TRANSCRIBE_TEST_TAG).fetchSemanticsNodes().isNotEmpty()) {
                button().assertIsOff()
                frames++
            }
        }
        assertTrue("the button appeared", frames > 0)
    }

    /**
     * While its recording still downloads, a note waits for dictation too, so the button is off and has nothing to
     * offer yet. Once the recording is there, a tap starts it.
     */
    @Test
    fun theButtonIsOffWhileTheRecordingDownloads() {
        downloading = 1
        show()
        button().assertIsOff().assertIsNotEnabled()

        finishDownloads()
        button().assertIsOff().assertIsEnabled()
        assertEquals("dictation holds the automatic attempt back", 0, speech.recognitions.get())

        button().performClick()
        awaitRecognitions(1)
        button().assertIsOn()
    }

    /** Without dictation nothing but the download is left to wait for, so the button stays on as before. */
    @Test
    fun theButtonIsOnWhileARecordingDownloadsWithoutDictation() {
        downloading = 1
        show()
        dictate(false)
        button().assertIsOn()

        dictate(true)
        button().assertIsOff()
    }

    /** A tap while the message's second recording downloads asks for it, so it starts as soon as it is there. */
    @Test
    fun aTapAsksForARecordingThatStillDownloads() {
        scope.storeResult(recording(0), AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, FINISHED))
        downloading = 1
        show(recordings = 2)

        button().assertIsOff().performClick().assertIsOn()
        composeRule.onNodeWithText(FINISHED).assertExists()
        finishDownloads()
        awaitRecognitions(1)
        assertTrue("dictation is still active", dictating)
    }

    /** A screen reader hears a switch that is off while a tap would start it, and on with progress once it runs. */
    @Test
    fun screenReadersHearWhatATapDoes() {
        show()
        button()
            .assertIsEnabled()
            .assertIsOff()
            .assertContentDescriptionEquals(speech.getString(R.string.transcribe_audio))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))

        dictate(false)
        awaitRecognitions(1)
        val working = speech.getString(R.string.audio_transcription_working)
        button()
            .assertIsOn()
            .assertContentDescriptionEquals(speech.getString(R.string.transcribe_audio))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, working))
    }

    /** The button beside the bubble. */
    private fun button() = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG)

    /** The attachment key of one recording of the message. */
    private fun recording(index: Int) = voicePlaybackKey(MESSAGE, index, 1uL)

    /** Shows the message's recordings with the one button they share. A downloading one has no file yet. */
    private fun show(recordings: Int = 1) {
        val files = List(recordings, ::audio)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceTranscription provides scope, LocalContext provides speech) {
                    Column {
                        files.forEachIndexed { index, file ->
                            val downloaded = index < files.size - downloading
                            ReceivedAudioTranscription(file.takeIf { downloaded }, recording(index), toggle)
                        }
                        AudioTranscriptionToggle(toggle)
                    }
                }
            }
        }
        if (composeRule.mainClock.autoAdvance) settle()
    }

    /** Prepares one downloaded recording. */
    private fun audio(index: Int): File =
        runBlocking {
            materializeVoiceAttachmentSource(speech, "voice-$index", index, ephemeralTestReference("audio/mp4")) {
                AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
            }
        }

    /** Starts or ends the person's dictation, and lets the waiting rows hear about it. */
    private fun dictate(active: Boolean) {
        composeRule.runOnIdle { dictating = active }
        settle()
    }

    /** Every recording arrives, and the rows get the time to start what must not start. */
    private fun finishDownloads() {
        composeRule.runOnIdle { downloading = 0 }
        settle()
    }

    /** Waits until [count] recognitions have reached the speech service. */
    private fun awaitRecognitions(count: Int) {
        composeRule.waitUntil(WAIT_MS) { speech.recognitions.get() == count }
        composeRule.waitForIdle()
    }

    /** The transcript stays hidden after dictation and only the [started] recognitions ever ran. */
    private fun assertNothingRunsAfterDictation(started: Int) {
        dictate(false)
        assertFalse(toggle.working)
        assertFalse(scope.shown(MESSAGE))
        button().assertIsOff()
        assertEquals(started, speech.recognitions.get())
    }

    /** Gives work that must not start the time to start, including its hops off the main thread. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Thread.sleep(SETTLE_STEP_MS)
        }
        composeRule.waitForIdle()
    }

    /** Counts recognitions as they look up the speech service off the main thread, and holds each one there. */
    private class HeldSpeechLookup(
        base: Context,
    ) : ContextWrapper(base) {
        private val held = CountDownLatch(1)
        val recognitions = AtomicInteger()

        /** Holds a recognition here. The interface asks on the main thread and gets its answer at once. */
        override fun getPackageManager(): PackageManager {
            if (held.count > 0 && Looper.myLooper() != Looper.getMainLooper()) {
                recognitions.incrementAndGet()
                held.await(HELD_SECONDS, TimeUnit.SECONDS)
            }
            return super.getPackageManager()
        }

        /** Lets every held recognition continue. */
        fun release() = held.countDown()
    }

    private companion object {
        const val MESSAGE = "voice-message"
        const val FINISHED = "Bonjour"
        const val FIRST_FRAMES = 10
        const val WAIT_MS = 5_000L
        const val HELD_SECONDS = 30L
        const val SETTLE_ROUNDS = 4
        const val SETTLE_STEP_MS = 25L
    }
}
