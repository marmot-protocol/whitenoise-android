package dev.ipf.whitenoise.android.ui.conversation

import android.app.Application
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsError
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryDirection
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryEdgeState
import dev.ipf.whitenoise.android.audio.tts.TtsMessageCursor
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.errorTts
import dev.ipf.whitenoise.android.audio.tts.idleTts
import dev.ipf.whitenoise.android.audio.tts.pausedTts
import dev.ipf.whitenoise.android.audio.tts.speakingTts
import dev.ipf.whitenoise.android.state.TtsRatePreferences
import dev.ipf.whitenoise.android.ui.common.ExplanationHostState
import dev.ipf.whitenoise.android.ui.common.LocalExplanationHost
import dev.ipf.whitenoise.android.ui.settings.ttsRateLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TtsTransportBarTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun label(resId: Int): String = app.getString(resId)

    @Test
    fun fourDistinctNavigationActionsInvokeTheirOwnCallbacks() {
        val clicks = mutableListOf<String>()
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onPreviousSentence = { clicks += "previousSentence" },
            onNextSentence = { clicks += "nextSentence" },
            onPreviousMessage = { clicks += "previousMessage" },
            onNextMessage = { clicks += "nextMessage" },
        )

        composeRule.onNodeWithText(label(R.string.tts_bar_previous_message)).assertDoesNotExist()
        composeRule.onNodeWithText(label(R.string.tts_bar_next_message)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).performClick()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).performClick()
        messageAction(R.string.tts_bar_previous_message).performClick()
        composeRule.waitForIdle()
        messageAction(R.string.tts_bar_next_message).performClick()
        composeRule.waitForIdle()

        assertEquals(
            listOf("previousSentence", "nextSentence", "previousMessage", "nextMessage"),
            clicks,
        )
    }

    /** A message jump runs on the tap, so a replacement speech queue during the menu exit cannot receive it. */
    @Test
    fun replacingTheSpeechSessionDuringTheMenuExitDoesNotRepeatTheJump() =
        checkMessageActionRunsOnTheTap(R.string.tts_bar_previous_message) { it.copy(sessionId = 2) }

    /** Natural advancement during the menu exit cannot turn the chosen jump into a second skip. */
    @Test
    fun advancingWithinTheSpeechSessionDuringTheMenuExitDoesNotRepeatTheJump() =
        checkMessageActionRunsOnTheTap(R.string.tts_bar_next_message) { it.copy(messageIndex = 2) }

    /** Changes playback after the tap and confirms that the menu accepts a fresh tap afterward. */
    private fun checkMessageActionRunsOnTheTap(
        actionLabel: Int,
        advance: (TtsState.Speaking) -> TtsState,
    ) {
        val original = speakingTts(1, 4, 1, 3, "Preview").copy(sessionId = 1)
        var state by mutableStateOf<TtsState>(original)
        var jumps = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                TtsTransportBarContent(
                    state = state,
                    rateOverride = 1.0f,
                    activeRate = 1.0f,
                    onPause = {},
                    onResume = {},
                    onPreviousSentence = {},
                    onNextSentence = {},
                    onPreviousMessage = { jumps++ },
                    onNextMessage = { jumps++ },
                    onRateSelected = {},
                    onStop = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }

        val action = messageAction(actionLabel).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        action.performClick()
        composeRule.runOnIdle {
            // The jump leaves from the message shown at the tap, before the menu finishes closing.
            assertEquals(1, jumps)
            state = advance(original)
        }
        composeRule.mainClock.advanceTimeBy(400)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(label(actionLabel)).assertDoesNotExist()
        assertEquals(1, jumps)
        composeRule.mainClock.autoAdvance = true
        messageAction(actionLabel).performClick()
        composeRule.waitForIdle()
        assertEquals(2, jumps)
    }

    @Test
    fun explainingAMessageActionDismissesTheMenuWithoutNavigating() {
        val explanations = ExplanationHostState()
        var jumps = 0
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview"),
            onPreviousMessage = { jumps++ },
            explanationHost = explanations,
        )

        val action =
            messageAction(R.string.tts_bar_previous_message)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .single { it.label == label(R.string.explanation_action_explain) }
        composeRule.runOnIdle { assertTrue(action.action()) }

        composeRule.onNodeWithText(label(R.string.tts_bar_previous_message)).assertDoesNotExist()
        assertEquals(label(R.string.tts_bar_previous_message), explanations.shown?.title)
        assertEquals(0, jumps)
    }

    @Test
    fun descriptiveBodyNavigatesWithoutMakingNestedControlsNavigate() {
        var bodyTaps = 0
        var pauseTaps = 0
        var stopTaps = 0
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onBodyClick = { bodyTaps += 1 },
            onPause = { pauseTaps += 1 },
            onStop = { stopTaps += 1 },
        )

        composeRule.onNodeWithTag(TTS_TRANSPORT_BODY_TAG).performTouchInput {
            click(Offset(width / 2f, height - 2f))
        }
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_pause)).performClick()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).performClick()

        assertEquals(1, bodyTaps)
        assertEquals(1, pauseTaps)
        assertEquals(1, stopTaps)
    }

    /** The compact progress row reports remaining time and omits the removed message detail rows. */
    @Test
    fun compactProgressShowsRemainingTimeWithoutMessageDetails() {
        renderBar(state = speakingTts(4, 20, 1, 12, "Preview", sentenceIndex = 2, sentenceCount = 8))

        composeRule.onNodeWithText("Preview").assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.tts_bar_progress, 3, 8, 2, 12)).assertDoesNotExist()
        composeRule
            .onNodeWithText(app.resources.getQuantityString(R.plurals.tts_bar_seconds_remaining, 12, 12))
            .assertIsDisplayed()
    }

    /** A multi-minute estimate reads as minutes and seconds, and TalkBack hears it in words (#3563). */
    @Test
    fun multiMinuteEstimateShowsMinutesAndSecondsWithASpokenDescription() {
        renderBar(
            state = speakingTts(4, 20, 1, 12, "Preview", sentenceIndex = 2, sentenceCount = 8),
            remainingSeconds = 312,
        )

        composeRule.onNodeWithText("~5m 12s left").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("About 5 minutes 12 seconds remaining").assertIsDisplayed()
        composeRule.onNodeWithText("~312s left").assertDoesNotExist()
    }

    /** Error and Preparing labels still replace the estimate, however long it is. */
    @Test
    fun errorAndPreparingLabelsTakePrecedenceOverAMultiMinuteEstimate() {
        var state: TtsState by mutableStateOf(errorTts(TtsError.Synthesis, 2, 4, 1, 3, "Preview"))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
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
                    remainingSeconds = 312,
                )
            }
        }

        composeRule.onNodeWithText(label(R.string.tts_bar_error)).assertIsDisplayed()
        composeRule.onNodeWithText("~5m 12s left").assertDoesNotExist()
        state = TtsState.Preparing(speakingTts(4, 20, 1, 12, "Preview", sentenceIndex = 2, sentenceCount = 8))
        composeRule.onNodeWithText(label(R.string.tts_bar_preparing)).assertIsDisplayed()
        composeRule.onNodeWithText("~5m 12s left").assertDoesNotExist()
    }

    @Test
    fun progressAnimationFramesAreHiddenFromAccessibility() {
        renderBar(
            state =
                speakingTts(
                    4,
                    20,
                    1,
                    12,
                    "Preview",
                    sentenceIndex = 2,
                    sentenceCount = 8,
                    messageProgressFraction = 0.35f,
                ),
        )

        composeRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            .assertCountEquals(0)
        composeRule
            .onNodeWithText(app.resources.getQuantityString(R.plurals.tts_bar_seconds_remaining, 12, 12))
            .assertIsDisplayed()
    }

    @Test
    fun pausedStateOffersPlayWithoutLosingNavigation() {
        var resumed = false
        renderBar(
            state = pausedTts(1, 4, 0, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onResume = { resumed = true },
        )

        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).assertIsEnabled()
        messageAction(R.string.tts_bar_previous_message).assertIsEnabled()
        messageAction(R.string.tts_bar_next_message).assertIsEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).assertIsEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_play)).performClick()
        assertEquals(true, resumed)
    }

    @Test
    fun errorStateDisablesNavigationButKeepsStop() {
        var stopped = false
        renderBar(
            state = errorTts(TtsError.Synthesis, 2, 4, 1, 3, "Preview"),
            onStop = { stopped = true },
        )

        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.more_options)).assertIsNotEnabled()
        composeRule.onNodeWithText(label(R.string.tts_bar_previous_message)).assertDoesNotExist()
        // Error clears the queue, so no play or pause control may exist —
        // a permanently disabled resume slot would lie to accessibility focus.
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_play)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_pause)).assertDoesNotExist()
        composeRule.onNodeWithText(label(R.string.tts_bar_error)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).performClick()
        assertEquals(true, stopped)
    }

    /** Recoverable paused errors keep navigation, Stop, clickable Retry banner, and polite announcement. */
    @Test
    fun pausedWithRecoverableErrorOffersRetryNavigationStopAndPoliteAnnouncement() {
        var retries = 0
        var bodyTaps = 0
        var stopped = false
        var skippedNext = false
        renderBar(
            state =
                pausedTts(1, 4, 0, 3, "Preview", sentenceIndex = 1, sentenceCount = 2).copy(
                    error = TtsError.AudioFocusDenied,
                ),
            onResume = { retries += 1 },
            onNextSentence = { skippedNext = true },
            onStop = { stopped = true },
            onBodyClick = { bodyTaps += 1 },
            historyEdge = TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older),
        )

        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).assertIsEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).assertIsEnabled().performClick()
        composeRule.onNodeWithContentDescription(label(R.string.more_options)).assertIsEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_play)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_retry)).assertIsEnabled().performClick()
        // Active paused playback error takes precedence over a stale history-edge failure and retries on tap.
        composeRule.onNodeWithText(label(R.string.tts_bar_history_error)).assertDoesNotExist()
        composeRule
            .onNodeWithText(label(R.string.tts_bar_focus_error_retry))
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .performClick()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).assertIsEnabled().performClick()

        assertEquals(2, retries)
        assertEquals(0, bodyTaps)
        assertTrue(skippedNext)
        assertTrue(stopped)
    }

    @Test
    fun rateButtonOpensPickerWithoutCyclingAndEveryPresetCanBeChosen() {
        val selections = mutableListOf<Float?>()
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onRateSelected = { selections += it },
        )
        val control = composeRule.onNodeWithContentDescription(rateControlDescription())

        control.performClick()
        composeRule.onNodeWithText(label(R.string.tts_settings_rate_system)).assertIsDisplayed()
        assertTrue(selections.isEmpty())

        composeRule
            .onNode(hasText(label(R.string.tts_settings_rate_system)) and isSelectable())
            .performClick()
        TtsRatePreferences.PRESET_RATES.forEach { rate ->
            control.performClick()
            composeRule.onNode(hasText(ttsRateLabel(rate, Locale.US)) and isSelectable()).performClick()
            composeRule.waitForIdle()
        }

        assertEquals(listOf<Float?>(null) + TtsRatePreferences.PRESET_RATES, selections)
    }

    @Test
    fun customRateEditorAppliesBoundariesAndOneDecimalNormalization() {
        val selections = mutableListOf<Float?>()
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onRateSelected = { selections += it },
        )

        listOf("0.1" to 0.1f, "10.0" to 10.0f, "1.26" to 1.3f).forEach { (input, expected) ->
            openCustomRateEditor()
            composeRule.onNode(hasSetTextAction()).performTextReplacement(input)
            composeRule.onNodeWithText(label(R.string.tts_rate_apply)).performClick()
            composeRule.waitForIdle()
            assertEquals(expected, selections.last())
        }
    }

    @Test
    fun customRateEditorBlocksInvalidInputWithAnInlineError() {
        val selections = mutableListOf<Float?>()
        renderBar(
            state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onRateSelected = { selections += it },
        )

        openCustomRateEditor()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("10.01")

        composeRule.onNodeWithText(label(R.string.tts_rate_custom_error)).assertIsDisplayed()
        composeRule.onNodeWithText(label(R.string.tts_rate_apply)).assertIsNotEnabled()
        assertTrue(selections.isEmpty())
    }

    @Test
    fun appliedCustomRateUpdatesTheVisibleControlImmediately() {
        composeRule.setContent {
            var rateOverride by remember { mutableStateOf<Float?>(1.0f) }
            WhiteNoiseTheme(darkTheme = false) {
                TtsTransportBarContent(
                    state = speakingTts(1, 4, 1, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
                    rateOverride = rateOverride,
                    activeRate = rateOverride ?: 1.0f,
                    onPause = {},
                    onResume = {},
                    onPreviousSentence = {},
                    onNextSentence = {},
                    onPreviousMessage = {},
                    onNextMessage = {},
                    onRateSelected = { rateOverride = it },
                    onStop = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }

        openCustomRateEditor()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("1.25")
        composeRule.onNodeWithText(label(R.string.tts_rate_apply)).performClick()

        val description = app.getString(R.string.tts_bar_rate_control, ttsRateLabel(1.3f, Locale.US))
        composeRule.onNodeWithContentDescription(description).assertIsDisplayed()
    }

    @Test
    fun narrowWidthAndLargeFontKeepEveryActionReachable() {
        renderBar(
            state = speakingTts(4, 20, 1, 12, "A long preview", sentenceIndex = 2, sentenceCount = 8),
            barWidth = 320,
            fontScale = 2f,
        )

        val barBounds = composeRule.onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
        listOf(
            R.string.tts_bar_skip_previous,
            R.string.tts_bar_pause,
            R.string.tts_bar_skip_next,
            R.string.more_options,
            R.string.tts_bar_stop,
        ).forEach { resId ->
            val action = composeRule.onNodeWithContentDescription(label(resId))
            action.performScrollTo().assertIsDisplayed()
            // Unclipped bounds inside the bar prove the action is fully
            // visible — assertIsDisplayed alone passes on partial clipping.
            val bounds = action.getUnclippedBoundsInRoot()
            assertTrue(
                "${label(resId)} must sit fully inside the bar, was $bounds within $barBounds",
                bounds.left >= barBounds.left &&
                    bounds.right <= barBounds.right &&
                    bounds.top >= barBounds.top &&
                    bounds.bottom <= barBounds.bottom,
            )
        }
    }

    @Test
    fun pendingEdgeLoadDisablesNavigationAndAnnouncesTheLoadingState() {
        renderBar(
            state = speakingTts(1, 4, 0, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            historyEdge = TtsHistoryEdgeState.Loading(TtsHistoryDirection.Older),
        )

        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.more_options)).assertIsNotEnabled()
        composeRule.onNodeWithText(label(R.string.tts_bar_history_loading)).assertIsDisplayed()
        // The status text must be a polite live region, or TalkBack never
        // narrates the state change to a listener who cannot see the bar.
        composeRule
            .onNodeWithText(label(R.string.tts_bar_history_loading))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        // Playback control stays live: only navigation waits for the page.
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_pause)).assertIsEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).assertIsEnabled()
    }

    @Test
    fun oneChunkNoRangeCompletionAnimatesProgressBeforeDismissal() {
        composeRule.mainClock.autoAdvance = false
        var state: TtsState by mutableStateOf(singleSentenceSpeakingState())
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                val displayState = rememberTtsTransportDisplayState(state) ?: return@WhiteNoiseTheme
                TtsTransportBarContent(
                    state = displayState,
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
                    modifier = Modifier.width(360.dp).testTag(BAR_TAG),
                )
            }
        }

        composeRule.onNodeWithTag(BAR_TAG).assertIsDisplayed()

        composeRule.runOnIdle {
            state = singleSentenceTerminalState()
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(BAR_TAG).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_pause)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_play)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_previous)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.tts_bar_skip_next)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(label(R.string.more_options)).assertIsNotEnabled()

        composeRule.mainClock.advanceTimeBy(201)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(BAR_TAG).assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(50)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(BAR_TAG).assertDoesNotExist()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h240dp-mdpi")
    fun shortWindowCapsTransportAndScrollsToEveryNativeAction() {
        val clicks = mutableListOf<String>()
        renderBar(
            state = speakingTts(4, 20, 1, 12, "A long preview for a short window", 2, 8),
            barWidth = 320,
            fontScale = 2f,
            onPreviousSentence = { clicks += "previous" },
            onNextSentence = { clicks += "next" },
            onPause = { clicks += "pause" },
            onStop = { clicks += "stop" },
        )
        val bar = composeRule.onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
        assertTrue("Transport must reserve at least 55% of the short window", bar.bottom - bar.top <= 108.dp)
        composeRule
            .onNodeWithContentDescription(label(R.string.tts_bar_skip_previous))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule
            .onNodeWithContentDescription(label(R.string.tts_bar_skip_next))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule
            .onNodeWithContentDescription(label(R.string.tts_bar_pause))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule
            .onNodeWithContentDescription(label(R.string.tts_bar_stop))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(listOf("previous", "next", "pause", "stop"), clicks)
    }

    /** At standard width, the preparing status gets the first row when it cannot fit beside all the actions. */
    @Test
    fun preparingStatusAtStandardWidthMovesActionsBelowTheLabel() {
        renderBar(state = TtsState.Preparing(singleSentenceSpeakingState()))

        val status = composeRule.onNodeWithText(label(R.string.tts_bar_preparing)).getUnclippedBoundsInRoot()
        val stop = composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).getUnclippedBoundsInRoot()
        assertTrue(stop.top >= status.bottom)
    }

    /** The fallback status identifies read-aloud and the stacked Stop action fits at narrow width. */
    @Test
    fun narrowReadAloudBarIdentifiesPlaybackAndKeepsStopInView() {
        renderBar(state = singleSentenceSpeakingState(), barWidth = 336, remainingSeconds = null)

        composeRule.onNodeWithText(label(R.string.read_aloud)).assertIsDisplayed()
        val bar = composeRule.onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
        val pause = composeRule.onNodeWithContentDescription(label(R.string.tts_bar_pause)).getUnclippedBoundsInRoot()
        val stop = composeRule.onNodeWithContentDescription(label(R.string.tts_bar_stop)).getUnclippedBoundsInRoot()
        assertTrue(stop.top >= pause.bottom)
        assertTrue(stop.right <= bar.right)
    }

    private fun singleSentenceSpeakingState() =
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

    private fun singleSentenceTerminalState() =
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

    @Test
    fun failedEdgeLoadKeepsNavigationEnabledForRetryAndShowsTheError() {
        var previousTaps = 0
        renderBar(
            state = pausedTts(1, 4, 0, 3, "Preview", sentenceIndex = 1, sentenceCount = 2),
            onPreviousMessage = { previousTaps += 1 },
            historyEdge = TtsHistoryEdgeState.Failed(TtsHistoryDirection.Older),
        )

        composeRule.onNodeWithText(label(R.string.tts_bar_history_error)).assertIsDisplayed()
        messageAction(R.string.tts_bar_previous_message).assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(1, previousTaps)
    }

    /** Composes the bar under test with the given fixture. */
    @Suppress("LongParameterList")
    private fun renderBar(
        state: TtsState,
        barWidth: Int = 360,
        fontScale: Float = 1f,
        onPause: () -> Unit = {},
        onResume: () -> Unit = {},
        onPreviousSentence: () -> Unit = {},
        onNextSentence: () -> Unit = {},
        onPreviousMessage: (TtsMessageCursor) -> Unit = {},
        onNextMessage: (TtsMessageCursor) -> Unit = {},
        onRateSelected: (Float?) -> Unit = {},
        onStop: () -> Unit = {},
        historyEdge: TtsHistoryEdgeState? = null,
        onBodyClick: (() -> Unit)? = null,
        remainingSeconds: Int? = 12,
        explanationHost: ExplanationHostState? = null,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalExplanationHost provides explanationHost) {
                WhiteNoiseTheme(darkTheme = false, fontScale = fontScale) {
                    TtsTransportBarContent(
                        state = state,
                        rateOverride = 1.0f,
                        activeRate = 1.0f,
                        onPause = onPause,
                        onResume = onResume,
                        onPreviousSentence = onPreviousSentence,
                        onNextSentence = onNextSentence,
                        onPreviousMessage = onPreviousMessage,
                        onNextMessage = onNextMessage,
                        onRateSelected = onRateSelected,
                        onStop = onStop,
                        remainingSeconds = remainingSeconds,
                        modifier = Modifier.width(barWidth.dp).testTag(BAR_TAG),
                        historyEdge = historyEdge,
                        onBodyClick = onBodyClick,
                    )
                }
            }
        }
    }

    /** Message steps live under More options; opens the menu and returns the named item. */
    private fun messageAction(resId: Int): SemanticsNodeInteraction {
        composeRule.onNodeWithContentDescription(label(R.string.more_options)).performClick()
        return composeRule.onNodeWithText(label(resId))
    }

    private fun rateControlDescription(): String {
        val rateLabel = ttsRateLabel(1.0f, Locale.US)
        return app.getString(R.string.tts_bar_rate_control, rateLabel)
    }

    private fun openCustomRateEditor() {
        composeRule.onNodeWithContentDescription(rateControlDescription()).performClick()
        composeRule.onNode(hasText(label(R.string.tts_rate_custom)) and isSelectable()).performClick()
    }

    private companion object {
        const val BAR_TAG = "tts-transport-bar"
    }
}
