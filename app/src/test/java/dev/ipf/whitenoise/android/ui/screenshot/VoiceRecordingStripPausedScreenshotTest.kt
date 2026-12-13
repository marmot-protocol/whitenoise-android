package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.media.AudioManager
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.AudioFocusOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingResult
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.ui.conversation.composer.RecordingStripLeading
import dev.ipf.whitenoise.android.ui.navigation.PersistentVoiceCapture
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File

/** Pixel baselines for the voice-recording strip and persistent capture controls. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class VoiceRecordingStripPausedScreenshotTest : ShotsComposeTest() {
    /** Captures a take paused by an in-app handoff: steady dot, kept timer and the resume control. */
    @Test fun voiceRecordingStripPausedLight() {
        val voiceRecording = recordingController()
        try {
            assertTrue(voiceRecording.start())
            assertTrue(
                AudioFocusOwner.acquire(
                    owner = AudioFocusOwner.Owner.Tts,
                    audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                    focusGain = AudioManager.AUDIOFOCUS_GAIN,
                    onFocusLoss = {},
                    onOwnerSurrender = {},
                ),
            )
            assertTrue(voiceRecording.isPaused)
            renderStrip(voiceRecording)
            composeRule.onNodeWithTag("composer.voice.resume").assertIsDisplayed()
            composeRule
                .onNodeWithTag(RECORDING_STRIP_TAG)
                .captureRoboImage("src/test/snapshots/composer_voice_recording_strip_paused_light.png")
        } finally {
            AudioFocusOwner.release(AudioFocusOwner.Owner.Tts)
            voiceRecording.release()
        }
    }

    /** Captures a locked take: the trash leaves, and the lock and Pause take the hint's place at the end. */
    @Test fun voiceRecordingStripLockedLight() {
        val voiceRecording = recordingController()
        try {
            assertTrue(voiceRecording.start())
            voiceRecording.lock()
            renderStrip(voiceRecording)
            composeRule.onNodeWithTag("composer.voice.pause").assertIsDisplayed()
            composeRule.onNodeWithTag("composer.voice.trash").assertDoesNotExist()
            composeRule
                .onNodeWithTag(RECORDING_STRIP_TAG)
                .captureRoboImage("src/test/snapshots/composer_voice_recording_strip_locked_light.png")
            composeRule.onNodeWithTag("composer.voice.pause").performTouchInput { click() }
            composeRule.mainClock.advanceTimeBy(32L)
            assertTrue(voiceRecording.isPaused)
            composeRule.onNodeWithTag("composer.voice.resume").performTouchInput { click() }
            composeRule.mainClock.advanceTimeBy(32L)
            assertTrue(!voiceRecording.isPaused)
        } finally {
            voiceRecording.release()
        }
    }

    /** Captures the closing spinner, mirrored at 200 % on AMOLED, while encoder finalization holds its tail window. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun voiceRecordingStripClosingShowsSpinner() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val recording =
            recordingController(
                scope = scope,
                dispatcher = dispatcher,
                elapsedRealtime = { scheduler.currentTime },
                onRecordingComplete = { file, _ -> file.delete() },
            )
        try {
            assertTrue(recording.start())
            scheduler.runCurrent()
            recording.stop()
            assertTrue(recording.isClosing)
            renderStrip(recording, ShotsLook.AmoledLargeRtl)
            composeRule.onNodeWithTag("composer.voice.closing").assertIsDisplayed()
            composeRule
                .onNodeWithTag(RECORDING_STRIP_TAG)
                .captureRoboImage("src/test/snapshots/composer_voice_recording_strip_closing_amoled_large_rtl.png")
        } finally {
            recording.release()
            scope.cancel()
            scheduler.advanceUntilIdle()
        }
    }

    @Test fun voiceCaptureCapsuleAmoled() {
        val recording = recordingController()
        try {
            assertTrue(recording.start())
            recording.lock()
            composeRule.setThemedContent(ShotsLook.Amoled) {
                PersistentVoiceCapture(recording, padStatusBars = false)
            }
            composeRule
                .onNodeWithTag("persistent-voice-capture")
                .captureRoboImage("src/test/snapshots/voice_capture_capsule_amoled.png")
        } finally {
            recording.release()
        }
    }

    private fun renderStrip(
        controller: VoiceRecordingController,
        look: ShotsLook = ShotsLook.Light,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setThemedSurface(
            look,
            modifier = Modifier.width(320.dp).height(48.dp).testTag(RECORDING_STRIP_TAG),
        ) {
            RecordingStripLeading(controller = controller)
        }
        composeRule.mainClock.advanceTimeBy(350L)
    }

    private fun recordingController(
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher),
        elapsedRealtime: () -> Long = { 0L },
        onRecordingComplete: (File, Long) -> Unit = { _, _ -> },
    ): VoiceRecordingController {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return VoiceRecordingController(
            context = context,
            outputDirectory = context.cacheDir,
            scope = scope,
            onPermissionRequest = { true },
            onRecordingComplete = onRecordingComplete,
            onError = {},
            recorderFactory = { _, file, _ -> PausableRecordingSession(file) },
            mainDispatcher = dispatcher,
            recorderDispatcher = dispatcher,
            elapsedRealtime = elapsedRealtime,
        )
    }

    private class PausableRecordingSession(
        private val file: File,
    ) : VoiceRecordingSession {
        override fun start() = file.writeText("captured audio")

        override fun stop(): VoiceRecordingResult? = VoiceRecordingResult(file, 0L)

        override fun cancel() {
            file.delete()
        }
    }

    private companion object {
        const val RECORDING_STRIP_TAG = "composer-voice-recording-strip"
    }
}
