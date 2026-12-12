package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsError
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryDirection
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryEdgeState
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.errorTts
import dev.ipf.whitenoise.android.audio.tts.idleTts
import dev.ipf.whitenoise.android.audio.tts.pausedTts
import dev.ipf.whitenoise.android.audio.tts.speakingTts
import dev.ipf.whitenoise.android.ui.conversation.TtsResumeFollowButton
import dev.ipf.whitenoise.android.ui.conversation.TtsTransportBarContent
import dev.ipf.whitenoise.android.ui.conversation.ttsTerminalCompletionDisplayState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pixel baselines for the compact read-aloud transport across playback states and themes.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class TtsTransportBarScreenshotTest : ShotsComposeTest() {
    @Test fun ttsTransportBarPreparingLight() {
        render(TtsState.Preparing(TtsState.Idle(sessionId = 1)), darkTheme = false)
        capture("tts_transport_bar_preparing_light")
    }

    @Test fun ttsTransportBarPreparingTargetDark() {
        render(TtsState.Preparing(speaking()), darkTheme = true)
        capture("tts_transport_bar_preparing_target_dark")
    }

    @Test fun ttsTransportBarSpeakingLight() {
        render(speaking(), darkTheme = false)
        capture("tts_transport_bar_speaking_light")
    }

    /** The longer label still fits a narrow bar at double font scale in RTL. */
    @Test fun ttsTransportBarMultiMinuteNarrowLargeFontRtl() {
        render(
            speaking(),
            darkTheme = false,
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
            remainingSeconds = MULTI_MINUTE_SECONDS,
            barWidth = NARROW_BAR_WIDTH,
        )
        capture("tts_transport_bar_multi_minute_narrow_large_font_rtl")
    }

    /** A paused transport bar offers Play and hides Pause. */
    @Test fun ttsTransportBarPausedOffersPlay() {
        render(paused(), darkTheme = false)
        composeRule.onNodeWithContentDescription(string(R.string.tts_bar_play)).assertExists()
        composeRule.onNodeWithContentDescription(string(R.string.tts_bar_pause)).assertDoesNotExist()
        capture("tts_transport_bar_paused_light")
    }

    /** A recoverable paused-error state keeps controls active and shows a clickable Retry banner. */
    @Test fun ttsTransportBarPausedRecoverableErrorLight() {
        render(paused().copy(error = TtsError.AudioFocusDenied), darkTheme = false)
        composeRule.onNodeWithContentDescription(string(R.string.tts_bar_retry)).assertExists()
        composeRule.onNodeWithText(string(R.string.tts_bar_focus_error_retry)).assertExists()
        capture("tts_transport_bar_paused_recoverable_error_light")
    }

    /** Recoverable paused-error status wraps cleanly at double font scale in RTL. */
    @Test fun ttsTransportBarPausedRecoverableErrorLargeFontRtl() {
        render(
            paused().copy(error = TtsError.Synthesis),
            darkTheme = false,
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
        )
        composeRule.onNodeWithContentDescription(string(R.string.tts_bar_retry)).assertExists()
        composeRule.onNodeWithText(string(R.string.tts_bar_error_retry)).assertExists()
        capture("tts_transport_bar_paused_recoverable_error_large_font_rtl")
    }

    @Test fun ttsTransportBarErrorLight() {
        render(error(), darkTheme = false)
        capture("tts_transport_bar_error_light")
    }

    /** While history is loading the transport bar shows the loading status text. */
    @Test fun ttsTransportBarHistoryLoadingShowsStatus() {
        render(speaking(), darkTheme = false, historyEdge = loadingEdge())
        composeRule.onNodeWithText(string(R.string.tts_bar_history_loading)).assertExists()
    }

    @Test fun ttsTransportBarHistoryErrorLight() {
        render(paused(), darkTheme = false, historyEdge = failedEdge())
        capture("tts_transport_bar_history_error_light")
    }

    @Test fun ttsTransportBarTerminalCompletionLight() {
        render(terminalCompletion(), darkTheme = false)
        capture("tts_transport_bar_terminal_completion_light")
    }

    @Test fun ttsResumeFollowLight() {
        renderResumeFollow()
        capture("tts_resume_follow_light")
    }

    /** Tts transport bar short window shows the capped native transport. */
    @Test
    @Config(sdk = [36], qualifiers = "w360dp-h240dp-mdpi")
    fun ttsTransportBarShortWindowShowsTheCappedNativeTransport() {
        render(speaking(), darkTheme = true, fontScale = 2f)
        capture("tts_transport_bar_short_window_dark")
    }

    private val preview = "Alice: The quick brown fox jumps over it"

    private fun speaking(): TtsState =
        speakingTts(
            chunkIndex = 4,
            chunkCount = 20,
            messageIndex = 1,
            messageCount = 12,
            messagePreview = preview,
            sentenceIndex = 2,
            sentenceCount = 8,
            messageProgressFraction = 0.35f,
        )

    private fun paused(): TtsState.Paused =
        pausedTts(
            chunkIndex = 4,
            chunkCount = 20,
            messageIndex = 1,
            messageCount = 12,
            messagePreview = preview,
            sentenceIndex = 2,
            sentenceCount = 8,
            messageProgressFraction = 0.35f,
        )

    private fun error(): TtsState =
        errorTts(
            error = TtsError.Synthesis,
            chunkIndex = 4,
            chunkCount = 20,
            messageIndex = 1,
            messageCount = 12,
            messagePreview = preview,
            sentenceIndex = 2,
            sentenceCount = 8,
        )

    private fun terminalCompletion(): TtsState {
        val lastActive =
            speakingTts(
                chunkIndex = 0,
                chunkCount = 1,
                messageIndex = 0,
                messageCount = 1,
                messagePreview = "Hello.",
                sentenceIndex = 0,
                sentenceCount = 1,
                messageProgressFraction = 0f,
                messageProgressGeneration = 1L,
            )
        val terminalIdle =
            idleTts(
                chunkIndex = 1,
                chunkCount = 1,
                messageIndex = 1,
                messageCount = 1,
                messagePreview = "Hello.",
                sentenceIndex = 1,
                sentenceCount = 1,
                messageProgressFraction = 1f,
                messageProgressGeneration = 1L,
            )
        return ttsTerminalCompletionDisplayState(lastActive, terminalIdle)
    }

    private fun loadingEdge(): TtsHistoryEdgeState = TtsHistoryEdgeState.Loading(TtsHistoryDirection.Older)

    private fun failedEdge(): TtsHistoryEdgeState = TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older)

    @Suppress("LongParameterList")
    private fun render(
        state: TtsState,
        darkTheme: Boolean,
        historyEdge: TtsHistoryEdgeState? = null,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        remainingSeconds: Int = 12,
        barWidth: Int = 360,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme, fontScale = fontScale, rtl = layoutDirection == LayoutDirection.Rtl) {
                TtsTransportBarContent(
                    state = state,
                    rateOverride = 1.0f,
                    activeRate = 1.0f,
                    onPause = {},
                    onResume = {},
                    onPreviousSentence = {},
                    onNextSentence = {},
                    onPreviousMessage = {},
                    onNextMessage = {},
                    onRateSelected = {},
                    onStop = {},
                    remainingSeconds = remainingSeconds,
                    modifier = Modifier.width(barWidth.dp).testTag(TAG),
                    historyEdge = historyEdge,
                )
            }
        }
    }

    private fun renderResumeFollow() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                TtsResumeFollowButton(
                    onClick = {},
                    modifier = Modifier.testTag(TAG),
                )
            }
        }
    }

    private fun string(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val TAG = "tts-transport-bar"
        const val MULTI_MINUTE_SECONDS = 312
        const val NARROW_BAR_WIDTH = 280
    }
}
