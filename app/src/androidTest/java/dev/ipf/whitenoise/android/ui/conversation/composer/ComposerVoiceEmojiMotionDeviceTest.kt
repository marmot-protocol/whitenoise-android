package dev.ipf.whitenoise.android.ui.conversation.composer

import android.graphics.PointF
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.audio.VoiceRecordingSession
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.media.injectTouchPath
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real-time capture of the production composer using an empty draft and an in-memory, silent recorder. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerVoiceEmojiMotionDeviceTest {
    @get:Rule val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext
    private val discarded = CountDownLatch(2)

    /** Track the timer across a diagonal lock and check that the cancel hint stays faded after release. */
    @Test fun diagonalLockAndCancel() {
        mountComposer()
        scenario.scenario.traceMotionFrames("voice_lock") { mark ->
            mark("lock")
            slideMic(towardCancel = 102f, up = 90f)
            assertTrue(device.wait(Until.hasObject(By.res("composer.voice.pause")), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
            mark("delete")
            val delete = By.desc(context.getString(R.string.voice_message_cancel))
            checkNotNull(device.wait(Until.findObject(delete), TIMEOUT_MS)).click()
            mark("cancel")
            slideMic(towardCancel = 145f, up = 0f)
            SystemClock.sleep(SETTLE_MS)
            assertTrue("Both recordings must be discarded", discarded.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertTrue(device.wait(Until.hasObject(By.res("composer.voice.launcher")), TIMEOUT_MS))
            assertTrue(device.wait(Until.gone(By.res("composer.voice.pause")), TIMEOUT_MS))
        }
    }

    /** Track the typed query and its matches until they disappear, then check that a new search is empty. */
    @Test fun closeAndReopenSearch() {
        mountComposer()
        scenario.scenario.traceMotionFrames("emoji_search") { mark ->
            mark("picker")
            val open = By.desc(context.getString(R.string.open_emoji_picker))
            checkNotNull(device.wait(Until.findObject(open), TIMEOUT_MS)).click()
            val search = By.res(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG)
            val field = By.res(EMOJI_PICKER_SEARCH_TEST_TAG)
            val close = By.res(EMOJI_PICKER_SEARCH_CLOSE_TEST_TAG)
            mark("search")
            checkNotNull(device.wait(Until.findObject(search), TIMEOUT_MS)).click()
            val editor = checkNotNull(device.wait(Until.findObject(field), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
            mark("type")
            editor.text = "happy"
            assertTrue(device.wait(Until.hasObject(By.text("happy")), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
            mark("close")
            checkNotNull(device.wait(Until.findObject(close), TIMEOUT_MS)).click()
            assertTrue(device.wait(Until.gone(field), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
            mark("reopen")
            checkNotNull(device.wait(Until.findObject(search), TIMEOUT_MS)).click()
            assertTrue(device.wait(Until.hasObject(field), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
            assertTrue(device.wait(Until.gone(By.text("happy")), TIMEOUT_MS))
            mark("empty_close")
            checkNotNull(device.wait(Until.findObject(close), TIMEOUT_MS)).click()
            SystemClock.sleep(SETTLE_MS)
            mark("back")
            device.pressBack()
            assertTrue(device.wait(Until.gone(search), TIMEOUT_MS))
            SystemClock.sleep(SETTLE_MS)
        }
    }

    /** Drags the microphone by the given distances in dp, mirroring the cancel gesture for either side. */
    private fun slideMic(
        towardCancel: Float,
        up: Float,
    ) {
        val launcher = By.res("composer.voice.launcher")
        val mic = checkNotNull(device.wait(Until.findObject(launcher), TIMEOUT_MS))
        SystemClock.sleep(SETTLE_MS)
        val center = mic.visibleCenter
        val density = context.resources.displayMetrics.density
        val direction = if (center.x > device.displayWidth / 2) -1f else 1f
        injectTouchPath(
            from = PointF(center.x.toFloat(), center.y.toFloat()),
            to = PointF(center.x + direction * towardCancel * density, center.y - up * density),
            steps = 48,
        )
    }

    /** Hosts the composer with real keyboard resizing and a silent recording session. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun mountComposer() {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val controller =
                VoiceRecordingController(
                    context = activity,
                    outputDirectory = activity.cacheDir,
                    scope = activity.lifecycleScope,
                    onPermissionRequest = { true },
                    onRecordingComplete = { _, _ -> error("The fixture never produces a voice note") },
                    onError = { throw it },
                    recorderFactory = { _, _, _ -> SilentSession() },
                )
            activity.setContent {
                DisposableEffect(controller) { onDispose { controller.release() } }
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .navigationBarsPadding()
                            .semantics { testTagsAsResourceId = true },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            voiceRecordingController = controller,
                        )
                    }
                }
            }
        }
    }

    private inner class SilentSession : VoiceRecordingSession {
        /** Lets the hold gesture start without opening the microphone. */
        override fun start() = Unit

        /** Returns no audio because the fixture only exercises discard gestures. */
        override fun stop() = null

        /** Counts each discard so the test can verify both the button and the swipe. */
        override fun cancel() = discarded.countDown()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 800L
    }
}
