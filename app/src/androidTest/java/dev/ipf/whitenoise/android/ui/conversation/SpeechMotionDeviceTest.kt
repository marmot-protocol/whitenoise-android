package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.PointF
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.applyPreComposeWindowBackground
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.ui.conversation.composer.APP_DICTATION_CONTROL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_DICTATION_COMPACT_ACTIONS_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.DICTATION_CONTINUE_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.TEXT_ATTACHMENT_READER_FILENAME_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.injectTouchPath
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TIMEOUT_MS = 5_000L
private const val HOLD_MS = 600L

/** Live-clock Pixel recordings using only local clip, recognition and read-aloud sessions. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class SpeechMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val composer = By.res("speech-composer")
    private val review = By.res("conversation.voice.review")
    private val discard = By.res("conversation.voice.review.discard")
    private val send = By.res("conversation.voice.review.send")
    private val pause = label(R.string.tts_bar_pause)

    /** Confirm two-row growth, dismissal, record-again retirement and both possible send outcomes. */
    @Test
    fun discardReplaceAndSubmitVoiceReviews() {
        val input = SpeechInputMotionFixture()
        record("voice_reviews", { input.Review() }) { mark ->
            val resting = node(composer).visibleBounds.height()
            change(mark, "completed_take", input::offer)
            check(node(composer).visibleBounds.height() > resting)
            checkTwoRows()
            tap(mark, "discard", discard)
            gone(review)
            check(node(composer).visibleBounds.height() == resting)
            change(mark, "another_take", input::offer)
            tap(mark, "record_again", label(R.string.voice_record_again))
            gone(review)
            change(mark, "replacement", input::offer)
            tap(mark, "submit", send)
            change(mark, "reject") {
                check(input.review.isSending)
                input.completeSend(false)
                check(!input.review.isSending && input.review.clip != null)
            }
            tap(mark, "retry", send)
            change(mark, "accept") {
                check(input.review.isSending)
                input.completeSend(true)
                check(input.review.clip == null)
            }
            gone(review)
            check(node(composer).visibleBounds.height() == resting)
        }
    }

    /** Exercise real waveform growth and timer crossfades with a synthetic frame-driven playback cursor. */
    @Test
    fun growWaveformPauseResumeAndSend() {
        val input = SpeechInputMotionFixture()
        record("voice_waveform", { input.Preview() }) { mark ->
            checkTwoRows()
            change(mark, "samples") { input.samples = FloatArray(64) { ((it * 17) % 29 + 1) / 30f } }
            tap(mark, "play", label(R.string.voice_message_play))
            SystemClock.sleep(900L)
            tap(mark, "pause", label(R.string.voice_message_pause))
            var paused = 0
            change(mark, "hold") {
                check(!input.playing && input.position > 1_000)
                paused = input.position
            }
            scenario.scenario.onActivity { check(input.position == paused) }
            tap(mark, "resume", label(R.string.voice_message_play))
            tap(mark, "send", send)
            node(By.text(context.getString(R.string.sending)))
            scenario.scenario.onActivity { check(input.sending && !input.playing && input.position > paused) }
        }
    }

    /** A single mounted pill changes phases and slots, then overflows and pans horizontally. */
    @Test
    fun listenPausePanAndFinishDictation() {
        val input = DictationMotionFixture()
        record("dictation_slots", { input.Composer() }) { mark ->
            val actions = By.res(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG)
            val expanded = node(actions).visibleBounds.width()
            change(mark, "ready", input::listen)
            SystemClock.sleep(1_000L)
            change(mark, "speech_pause") { input.process(finish = false) }
            change(mark, "speech", input::listen)
            change(mark, "narrow") { input.narrow = true }
            val bounds = node(actions).visibleBounds
            check(bounds.width() < expanded)
            val paste = label(R.string.paste_dictation_transcript)
            val before = node(paste).visibleBounds.centerX()
            val y = bounds.exactCenterY()
            mark("pan")
            // Start inside the strip so Android's right-edge Back gesture cannot claim the drag.
            injectTouchPath(PointF(bounds.exactCenterX(), y), PointF(bounds.left.toFloat(), y), steps = 18)
            settle()
            check(node(paste).visibleBounds.centerX() < before)
            change(mark, "restore") { input.narrow = false }
            change(mark, "paste_pending") { input.process(finish = true) }
            check(node(actions).visibleBounds.width() < expanded)
            change(mark, "continue_available") {
                input.facts = input.facts.copy(continueAvailable = true, keepsLeadingSlot = true)
            }
            node(By.res(DICTATION_CONTINUE_TAG))
            change(mark, "follow_up") {
                input.listen()
                input.facts =
                    input.facts.copy(
                        captureInProgress = true,
                        continueAvailable = false,
                        previousPending = true,
                        processingDeliveryMode = null,
                    )
            }
            gone(By.res(DICTATION_CONTINUE_TAG))
            change(mark, "completed") { input.state = ConversationDictationState.Idle }
            gone(actions)
        }
    }

    /** Lift the newest reversed rows, release them and remove the capsule while the transcript is raised. */
    @Test
    fun liftNewestRowsAndDismissFloatingDictation() {
        val input = DictationMotionFixture()
        input.listen()
        record("dictation_lift", { input.Floating() }) { mark ->
            val capsule = By.res(APP_DICTATION_CONTROL_TAG)
            node(capsule)
            val x = device.displayWidth / 2f
            val y = device.displayHeight / 2f
            val distance = 62f * context.resources.displayMetrics.density
            mark("pull")
            injectTouchPath(PointF(x, y), PointF(x, y - distance), steps = 16)
            settle()
            change(mark, "dismiss") {
                check(input.reveal.liftPx > 0f)
                input.state = ConversationDictationState.Idle
            }
            gone(capsule)
            scenario.scenario.onActivity { check(input.reveal.liftPx == 0f) }
        }
    }

    /** Reveal an offscreen tall message, confirm its measured correction and move within the mounted row. */
    @Test
    fun approachAndFollowSpokenSentences() {
        val speech = SpeechFollowMotionFixture()
        record("speech_transcript", { speech.Transcript() }) { mark ->
            node(By.text(context.getString(R.string.tts_bar_preparing)))
            change(mark, "start", speech::start)
            speech.awaitExposure(0)
            check(speech.approached && speech.corrected)
            settle()
            change(mark, "next_page") { speech.seek(18) }
            speech.awaitExposure(18)
            settle()
            change(mark, "earlier_passage") { speech.seek(3) }
            speech.awaitExposure(3)
            settle()
            tap(mark, "pause", pause)
            tap(mark, "resume", label(R.string.tts_bar_play))
            node(pause)
        }
    }

    /** Interrupt the live reader's automatic scroll before the 180 ms tween completes, then resume following. */
    @Test
    fun interruptAndResumeAttachmentSpeech() {
        val speech = SpeechFollowMotionFixture()
        record("speech_reader", { speech.Reader() }) { mark ->
            val resume = label(R.string.tts_resume_follow)
            node(By.res(TEXT_ATTACHMENT_READER_FILENAME_TAG))
            tap(mark, "read", label(R.string.read_aloud))
            node(pause)
            change(mark, "progress", speech::advance)
            change(mark, "beyond_page") { speech.seek(15) }
            gone(By.res(TEXT_ATTACHMENT_READER_FILENAME_TAG))
            gone(resume)
            val x = device.displayWidth / 2f
            val y = device.displayHeight / 2f
            mark("advance")
            scenario.scenario.onActivity { speech.seek(30) }
            SystemClock.sleep(55L)
            mark("interrupt")
            injectTouchPath(PointF(x, y), PointF(x, y * 1.4f), steps = 28)
            settle()
            node(resume)
            change(mark, "while_suspended") { speech.seek(6) }
            tap(mark, "resume", resume)
            gone(resume)
        }
    }

    private fun checkTwoRows() {
        node(review)
        val play = node(label(R.string.voice_message_play)).visibleBounds
        check(play.bottom <= node(discard).visibleBounds.top)
    }

    private fun label(id: Int) = By.desc(context.getString(id))

    private fun node(selector: BySelector): UiObject2 {
        val result = device.wait(Until.findObject(selector), TIMEOUT_MS)
        return checkNotNull(result) { "Missing $selector" }
    }

    private fun gone(selector: BySelector) {
        check(device.wait(Until.gone(selector), TIMEOUT_MS)) { "Still visible $selector" }
        settle()
    }

    private fun settle() = SystemClock.sleep(HOLD_MS)

    private fun change(
        mark: (String) -> Unit,
        action: String,
        apply: () -> Unit,
    ) {
        mark(action)
        scenario.scenario.onActivity { apply() }
        settle()
    }

    private fun tap(
        mark: (String) -> Unit,
        action: String,
        selector: BySelector,
    ) {
        val bounds = node(selector).visibleBounds
        mark(action)
        check(device.click(bounds.centerX(), bounds.centerY()))
        settle()
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun record(
        name: String,
        content: @Composable () -> Unit,
        exercise: ((String) -> Unit) -> Unit,
    ) {
        scenario.scenario.traceMotionFrames(name) { mark ->
            mark("mount")
            scenario.scenario.onActivity { activity ->
                activity.enableEdgeToEdge()
                activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
                activity.setContent {
                    WhiteNoiseTheme(darkTheme = true, amoled = true) {
                        Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                            Box(Modifier.fillMaxSize().systemBarsPadding(), Alignment.BottomCenter) { content() }
                        }
                    }
                }
            }
            settle()
            exercise(mark)
            settle()
        }
    }
}
