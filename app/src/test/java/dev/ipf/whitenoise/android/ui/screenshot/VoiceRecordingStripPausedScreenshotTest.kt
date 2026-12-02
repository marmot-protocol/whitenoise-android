package dev.ipf.whitenoise.android.ui.screenshot

import android.media.AudioManager
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.AudioFocusOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingResult
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.ui.conversation.composer.RecordingStripLeading
import dev.ipf.whitenoise.android.ui.navigation.PersistentVoiceCapture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pixel baselines for the voice-recording strip and persistent capture controls. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class VoiceRecordingStripPausedScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Captures a take paused by an in-app handoff: steady dot, kept timer and the resume control. */
    @Test
    fun voiceRecordingStripPausedLight() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val voiceRecording =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                onPermissionRequest = { true },
                onRecordingComplete = { _, _ -> },
                onError = {},
                recorderFactory = { _, file, _ -> PausableRecordingSession(file) },
                mainDispatcher = Dispatchers.Unconfined,
                recorderDispatcher = Dispatchers.Unconfined,
                elapsedRealtime = { 0L },
            )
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
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(modifier = Modifier.width(320.dp).height(48.dp).testTag(RECORDING_STRIP_TAG)) {
                        RecordingStripLeading(controller = voiceRecording)
                    }
                }
            }
            composeRule.mainClock.advanceTimeBy(350L)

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
    @Test
    fun voiceRecordingStripLockedLight() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val voiceRecording =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                onPermissionRequest = { true },
                onRecordingComplete = { _, _ -> },
                onError = {},
                recorderFactory = { _, file, _ -> PausableRecordingSession(file) },
                mainDispatcher = Dispatchers.Unconfined,
                recorderDispatcher = Dispatchers.Unconfined,
                elapsedRealtime = { 0L },
            )
        try {
            assertTrue(voiceRecording.start())
            voiceRecording.lock()
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(modifier = Modifier.width(320.dp).height(48.dp).testTag(RECORDING_STRIP_TAG)) {
                        RecordingStripLeading(controller = voiceRecording)
                    }
                }
            }
            composeRule.mainClock.advanceTimeBy(350L)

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

    /** Captures the closing spinner while encoder finalization is held at the start of its tail window. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun voiceRecordingStripClosingLargeRtl() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val recording =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = scope,
                onPermissionRequest = { true },
                onRecordingComplete = { file, _ -> file.delete() },
                onError = {},
                recorderFactory = { _, file, _ -> PausableRecordingSession(file) },
                mainDispatcher = dispatcher,
                recorderDispatcher = dispatcher,
                elapsedRealtime = { scheduler.currentTime },
            )
        try {
            assertTrue(recording.start())
            scheduler.runCurrent()
            recording.stop()
            assertTrue(recording.isClosing)
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 2f) {
                        Surface(modifier = Modifier.width(320.dp).height(48.dp).testTag(RECORDING_STRIP_TAG)) {
                            RecordingStripLeading(controller = recording)
                        }
                    }
                }
            }
            composeRule.mainClock.advanceTimeBy(350L)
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

    @Test
    fun voiceCaptureCapsuleAmoled() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val recording =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                onPermissionRequest = { true },
                onRecordingComplete = { _, _ -> },
                onError = {},
                recorderFactory = { _, file, _ -> PausableRecordingSession(file) },
                mainDispatcher = Dispatchers.Unconfined,
                recorderDispatcher = Dispatchers.Unconfined,
                elapsedRealtime = { 0L },
            )
        try {
            assertTrue(recording.start())
            recording.lock()
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    PersistentVoiceCapture(recording, padStatusBars = false)
                }
            }
            composeRule
                .onNodeWithTag("persistent-voice-capture")
                .captureRoboImage("src/test/snapshots/voice_capture_capsule_amoled.png")
        } finally {
            recording.release()
        }
    }

    /** Stands in for the platform encoder so the strip can be captured mid-take. */
    private class PausableRecordingSession(
        private val file: java.io.File,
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
