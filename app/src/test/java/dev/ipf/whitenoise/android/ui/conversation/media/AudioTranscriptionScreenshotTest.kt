@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.translation.MessageSideDisc
import dev.ipf.whitenoise.android.translation.MessageSideDiscIcon
import dev.ipf.whitenoise.android.translation.MessageSideDiscSpacing
import dev.ipf.whitenoise.android.translation.MessageTranslationToggleSlotWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.MediaCaptionFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleBottomAlignmentLine
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageInlineFooter
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * A received voice message keeps its transcribe disc in the side gutter, like translation, and shows the
 * transcript as labelled body text directly beneath the voice row inside the same bubble; no dialog is ever shown.
 */
@Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalRoborazziApi::class)
class AudioTranscriptionScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    @Test fun idleLight() = capture("idle-light", null)

    /** A transcript that leaves room on its last line keeps the time beside it instead of on a new row. */
    @Test fun shortTranscriptSharesItsLastLineWithTheTimestamp() {
        composeRule.setContent {
            AudioTranscriptWithFooter(AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Hello")) {
                Text("12:34", style = MaterialTheme.typography.labelSmall)
            }
        }
        val transcript = composeRule.onNodeWithText("Hello").getUnclippedBoundsInRoot()
        val timestamp = composeRule.onNodeWithText("12:34").getUnclippedBoundsInRoot()
        assertTrue(transcript.right < timestamp.left)
        assertTrue(timestamp.top < transcript.bottom && timestamp.bottom > transcript.top)
    }

    /** An edge tap in the wide gutter toggles the action, while its press state stays inside the disc. */
    @Test fun pressedDiscKeepsCircularFeedback() = capturePressed("pressed-dark", Appearance.DARK)

    /** The off-state feedback is also visible and circular in the light theme. */
    @Test fun pressedDiscLight() = capturePressed("pressed-light", Appearance.LIGHT)

    /** The active disc keeps its circular feedback with large text and RTL in AMOLED. */
    @Test
    fun pressedOnAmoledRtlLarge() = capturePressed("pressed-amoled-rtl-large-on", Appearance.AMOLED_RTL, completed())

    /** Samples the quick tap, release fade and held shape without changing the fixture's toggle state. */
    private fun capturePressed(
        name: String,
        appearance: Appearance,
        state: AudioTranscriptUi? = null,
    ) {
        val requests = mutableListOf<Boolean>()
        val toggleTo = state == null
        composeRule.setContent { PressedVoicePreview(appearance, state) { requests += it } }
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG)
        val idle = disc.captureToImage().toPixelMap()
        val middleX = idle.width / 2
        val middleY = idle.height / 2
        composeRule.mainClock.autoAdvance = false
        disc.performTouchInput { click(Offset(2f, center.y)) }
        composeRule.mainClock.advanceTimeByFrame()
        val released = disc.captureToImage().toPixelMap()
        assertTrue(
            "a quick edge tap still gives feedback",
            idle[middleX + 9, middleY] != released[middleX + 9, middleY],
        )
        composeRule.mainClock.advanceTimeBy(300)
        assertEquals(listOf(toggleTo), requests)
        val faded = disc.captureToImage().toPixelMap()
        assertEquals("feedback fades to idle", idle[middleX + 9, middleY], faded[middleX + 9, middleY])
        disc.performTouchInput { down(Offset(2f, center.y)) }
        composeRule.mainClock.advanceTimeBy(300)
        val pressed = disc.captureToImage().toPixelMap()
        assertTrue("the disc responds to the edge press", idle[middleX + 9, middleY] != pressed[middleX + 9, middleY])
        assertEquals("the gutter has no state layer", idle[2, middleY], pressed[2, middleY])
        assertEquals("clipped disc corner", idle[middleX + 10, middleY + 10], pressed[middleX + 10, middleY + 10])
        assertEquals(listOf(toggleTo), requests)
        composeRule.onNodeWithTag(FRAME).captureRoboImage("src/test/snapshots/audio-transcription-$name.png")
        disc.performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(300)
        assertEquals(listOf(toggleTo, toggleTo), requests)
    }

    /** Uses a scrolling parent so the control receives the same delayed press interactions as a chat row. */
    @Composable
    private fun PressedVoicePreview(
        appearance: Appearance,
        state: AudioTranscriptUi?,
        onToggle: (Boolean) -> Unit,
    ) {
        val amoledRtl = appearance == Appearance.AMOLED_RTL
        val direction = if (amoledRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        ShotsTheme(
            darkTheme = appearance != Appearance.LIGHT,
            amoled = amoledRtl,
            fontScale = if (amoledRtl) 2f else 1f,
            rtl = direction == LayoutDirection.Rtl,
        ) {
            LazyColumn {
                item {
                    Surface(Modifier.width(360.dp).testTag(FRAME)) {
                        IncomingVoiceMessage(state, onToggle = onToggle)
                    }
                }
            }
        }
    }

    @Test
    fun processingDark() = capture("working-dark", AudioTranscriptUi(AudioTranscriptPhase.WORKING), Appearance.DARK)

    @Test fun completedLight() = capture("complete-light", completed())

    @Test fun completedDark() = capture("complete-dark", completed(), Appearance.DARK)

    @Test fun completedLargeRtlAmoled() = capture("complete-amoled-rtl-large", completed(), Appearance.AMOLED_RTL)

    /** The production frame: the player on top, the transcript, then the time, all in one bubble. */
    @Test
    fun completedInBubbleLight() = capture("bubble-light", completed(), placement = TranscriptPlacement.SEPARATE_FOOTER)

    @Test fun completedInBubbleAmoledRtlLarge() {
        capture("bubble-amoled-rtl-large", completed(), Appearance.AMOLED_RTL, TranscriptPlacement.SEPARATE_FOOTER)
    }

    @Test fun completedWithFooterLight() = captureFooter("footer-light", Appearance.LIGHT)

    @Test fun completedWithFooterDark() = captureFooter("footer-dark", Appearance.DARK)

    @Test fun completedWithFooterAmoledRtlLarge() = captureFooter("footer-amoled-rtl-large", Appearance.AMOLED_RTL)

    /** A translated transcript replaces the original under the player, with the translate disc turned on. */
    @Test fun translatedInBubbleLight() {
        capture("bubble-translated-light", translated(), placement = TranscriptPlacement.SEPARATE_FOOTER)
    }

    /** The translated transcript under the player in the dark theme. */
    @Test fun translatedInBubbleDark() {
        capture("bubble-translated-dark", translated(), Appearance.DARK, TranscriptPlacement.SEPARATE_FOOTER)
    }

    /** The translated transcript under the player in AMOLED, right to left, at a large text size. */
    @Test fun translatedInBubbleAmoledRtlLarge() {
        val placement = TranscriptPlacement.SEPARATE_FOOTER
        capture("bubble-translated-amoled-rtl-large", translated(), Appearance.AMOLED_RTL, placement)
    }

    /** Beside the timestamp a translated transcript keeps the same last line as the original. */
    @Test fun translatedWithFooterLight() {
        capture("footer-translated-light", translated(), placement = TranscriptPlacement.SHARED_FOOTER)
    }

    /** The translated transcript beside the timestamp in the dark theme. */
    @Test fun translatedWithFooterDark() {
        capture("footer-translated-dark", translated(), Appearance.DARK, TranscriptPlacement.SHARED_FOOTER)
    }

    /** The translated transcript beside the timestamp in AMOLED, right to left, at a large text size. */
    @Test fun translatedWithFooterAmoledRtlLarge() {
        val placement = TranscriptPlacement.SHARED_FOOTER
        capture("footer-translated-amoled-rtl-large", translated(), Appearance.AMOLED_RTL, placement)
    }

    /** Screen readers hear whether the text was generated or also translated, in both places it can appear. */
    @Test fun screenReadersHearThatATranscriptIsTranslated() {
        var transcript by mutableStateOf(completed())
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    AudioTranscriptBody(state = transcript, onRetry = {}, onGetProvider = {})
                    AudioTranscriptWithFooter(transcript) { VoiceTimestamp() }
                }
            }
        }
        val spoken = composeRule.onAllNodesWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertCountEquals(2)
        val labels =
            listOf(
                completed() to R.string.audio_transcription_generated,
                translated() to R.string.audio_transcription_translated,
            )
        labels.forEach { (shown, label) ->
            composeRule.runOnIdle { transcript = shown }
            val description = RuntimeEnvironment.getApplication().getString(label)
            spoken.assertAll(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description))
        }
    }

    private fun captureFooter(
        name: String,
        appearance: Appearance,
    ) {
        val transcript =
            AudioTranscriptUi(
                AudioTranscriptPhase.COMPLETE,
                "The train leaves at ten. I will meet you by the station roundabout.",
            )
        capture(name, transcript, appearance, TranscriptPlacement.SHARED_FOOTER)
    }

    /** Automatic mode shows a transcript that is already known at once, with the disc on and no tap. */
    @Test fun automaticShowsKnownTranscriptWithoutTap() {
        val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = true)
        scope.storeResult(ATTACHMENT, completed())
        setReceivedTranscription(scope, File("never-read.ogg"))
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(completed().text).assertIsDisplayed()
        composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertIsOn()
    }

    /** Turning the disc off hides the transcript but keeps it, so turning it on again shows it immediately. */
    @Test fun hidingKeepsTranscriptForTheNextShow() {
        val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = true)
        scope.storeResult(ATTACHMENT, completed())
        setReceivedTranscription(scope, File("never-read.ogg"))
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG)
        disc.performClick().assertIsOff()
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertDoesNotExist()
        disc.performClick().assertIsOn()
        composeRule.onNodeWithText(completed().text).assertIsDisplayed()
    }

    /**
     * An automatic failure stays quiet after the recording returns. An explicit request still runs and shows guidance.
     */
    @Test fun automaticFailureStaysQuietUntilRequested() {
        val scope = VoiceTranscriptionScope(ReceivedVoiceTranscripts(), "alice", automatic = true)
        val file = File.createTempFile("voice", ".ogg").apply { deleteOnExit() }
        var mounted by mutableStateOf(true)
        setReceivedTranscription(scope, file) { mounted }
        composeRule.waitUntil(TIMEOUT_MS) {
            val discs = composeRule.onAllNodes(hasTestTag(AUDIO_TRANSCRIBE_TEST_TAG) and isOff())
            discs.fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(scope.shown(MESSAGE))
        composeRule.runOnIdle { mounted = false }
        composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle { mounted = true }
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertIsOff()
        composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertDoesNotExist()
        composeRule
            .onNodeWithTag(FRAME)
            .captureRoboImage("src/test/snapshots/audio-transcription-automatic-failure-returned.png")
        disc.performClick()
        composeRule.waitUntil(TIMEOUT_MS) {
            composeRule.onAllNodesWithTag(AUDIO_TRANSCRIPT_TEST_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(scope.requestedExplicitly(MESSAGE))
        composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertIsOn()
    }

    private fun setReceivedTranscription(
        scope: VoiceTranscriptionScope,
        file: File,
        mounted: () -> Boolean = { true },
    ) {
        val toggle = AudioTranscriptionToggleState(MESSAGE)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalVoiceTranscription provides scope) {
                    if (mounted()) {
                        Surface(Modifier.width(360.dp).testTag(FRAME)) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f, fill = false)) {
                                    VoiceRecording()
                                    ReceivedAudioTranscription(file, ATTACHMENT, toggle)
                                }
                                AudioTranscriptionToggle(toggle, Modifier.width(MessageTranslationToggleSlotWidth))
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun missingProviderLargeRtl() =
        capture(
            "missing-amoled-rtl-large",
            AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = AttachmentSpeechFailure.PROVIDER_MISSING),
            Appearance.AMOLED_RTL,
        )

    @Test fun outdatedProviderLargeRtl() =
        capture(
            "outdated-amoled-rtl-large",
            AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = AttachmentSpeechFailure.PROVIDER_OUTDATED),
            Appearance.AMOLED_RTL,
        )

    /** A missing speech model leads to the installed speech app, where it can be added. */
    @Test fun missingModelLight() = captureFailure("model-needed-light", AttachmentSpeechFailure.MODEL_NEEDED)

    /** A model that is still downloading says so instead of blaming the recording. */
    @Test fun downloadingModelDark() {
        captureFailure("model-downloading-dark", AttachmentSpeechFailure.MODEL_DOWNLOADING, Appearance.DARK)
    }

    /** An unsupported language wraps with large mirrored text and keeps its recovery visible. */
    @Test fun unsupportedLanguageLargeRtl() =
        captureFailure(
            "language-unsupported-amoled-rtl-large",
            AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED,
            Appearance.AMOLED_RTL,
        )

    /** Captures a requested transcript that ended in [failure]. */
    private fun captureFailure(
        name: String,
        failure: AttachmentSpeechFailure,
        appearance: Appearance = Appearance.LIGHT,
    ) = capture(name, AudioTranscriptUi(AudioTranscriptPhase.FAILED, failure = failure), appearance)

    /** One tap on the side disc requests the transcript and a second tap hides it, without any dialog. */
    @Test fun singleTapTogglesWithoutDialog() {
        val requests = mutableListOf<Boolean>()
        composeRule.setContent {
            WhiteNoiseTheme {
                var on by remember { mutableStateOf(false) }
                AudioTranscribeDisc(
                    on = on,
                    working = false,
                    enabled = true,
                    onToggle = {
                        requests += it
                        on = it
                    },
                )
            }
        }
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG)
        disc.assertIsOff().performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        disc.assertIsOn().performClick()
        disc.assertIsOff()
        assertEquals(listOf(true, false), requests)
    }

    /** The disc stays hidden until a received recording registers, so other bubbles keep an empty gutter. */
    @Test fun toggleEmitsNothingWithoutRecording() {
        val toggle = AudioTranscriptionToggleState()
        composeRule.setContent { WhiteNoiseTheme { AudioTranscriptionToggle(toggle) } }
        composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            toggle.register(Any(), ATTACHMENT, ready = true, working = false, failedAutomatically = false)
        }
        composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertIsDisplayed().assertIsOff()
    }

    /** Records three actual inline transcript toggles without adding fixture-only motion. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun captureTranscriptFrames() = captureTranscriptToggles("transcript", TranscriptPlacement.SEPARATE_FOOTER)

    /** Records the timestamp and transcript animating together in the shared footer. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun captureSharedFooterFrames() =
        captureTranscriptToggles(
            "transcript-shared-footer",
            TranscriptPlacement.SHARED_FOOTER,
        )

    private fun captureTranscriptToggles(
        directory: String,
        placement: TranscriptPlacement,
    ) {
        org.junit.Assume.assumeTrue(System.getenv("ANIMATION_CAPTURE_FRAMES") == "1")
        val output = File("build/animation-frames", directory)
        check(!output.exists()) { "Archive the previous transcript output at ${output.path} first" }
        check(output.mkdirs())
        val shown = mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    IncomingVoiceMessage(
                        state = if (shown.value) completed() else null,
                        placement = placement,
                        onToggle = { shown.value = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        repeat(3) { cycle ->
            captureTranscriptTransition(File(output, "cycle_$cycle/forward"), shown = true)
            captureTranscriptTransition(File(output, "cycle_$cycle/reverse"), shown = false)
        }
    }

    private fun captureTranscriptTransition(
        folder: File,
        shown: Boolean,
    ) {
        check(folder.mkdirs())
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG)
        if (shown) disc.assertIsOff() else disc.assertIsOn()
        captureScreenRoboImage(File(folder, "source.png").path)
        disc.performClick()
        composeRule.runOnIdle {
            androidx.compose.runtime.snapshots.Snapshot
                .sendApplyNotifications()
        }
        repeat(33) { frame ->
            composeRule.mainClock.advanceTimeBy(16)
            composeRule.waitForIdle()
            captureScreenRoboImage(File(folder, "frame-%03d.png".format(frame)).path)
        }
        if (shown) {
            disc.assertIsOn()
            composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertIsDisplayed()
        } else {
            disc.assertIsOff()
            composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertDoesNotExist()
        }
        composeRule.onNode(isDialog()).assertDoesNotExist()
    }

    private fun capture(
        name: String,
        state: AudioTranscriptUi?,
        appearance: Appearance = Appearance.LIGHT,
        placement: TranscriptPlacement = TranscriptPlacement.BODY,
    ) {
        val amoledRtl = appearance == Appearance.AMOLED_RTL
        val direction = if (amoledRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        composeRule.setContent {
            ShotsTheme(
                darkTheme = appearance != Appearance.LIGHT,
                amoled = amoledRtl,
                fontScale = if (amoledRtl) 2f else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface(modifier = Modifier.width(360.dp).testTag(FRAME)) {
                    IncomingVoiceMessage(state, placement = placement)
                }
            }
        }
        val disc = composeRule.onNodeWithTag(AUDIO_TRANSCRIBE_TEST_TAG).assertIsDisplayed()
        if (state == null) disc.assertIsOff() else disc.assertIsOn()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        if (placement == TranscriptPlacement.SHARED_FOOTER) {
            composeRule.onNodeWithTag(AUDIO_TRANSCRIPT_TEST_TAG).assertIsDisplayed()
            composeRule.onNodeWithText(VOICE_TIMESTAMP).assertIsDisplayed()
        }
        composeRule.onNodeWithTag(FRAME).captureRoboImage("src/test/snapshots/audio-transcription-$name.png")
    }

    /** A received voice message with its avatar, bubble and side buttons in the production order. */
    @Composable
    private fun IncomingVoiceMessage(
        state: AudioTranscriptUi?,
        placement: TranscriptPlacement = TranscriptPlacement.BODY,
        onToggle: (Boolean) -> Unit = {},
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            MessageSenderAvatarSlot(
                showSenderAvatar = true,
                title = "Alex",
                seed = "alex",
                pictureUrl = null,
                enabled = true,
                alignToBubbleBottom = true,
                onClick = {},
            )
            Column(modifier = Modifier.weight(1f, fill = false).alignBy(MessageBubbleBottomAlignmentLine)) {
                if (placement != TranscriptPlacement.BODY) {
                    val sharedFooter = placement == TranscriptPlacement.SHARED_FOOTER
                    val footerTranscript =
                        state?.takeIf { sharedFooter && it.phase == AudioTranscriptPhase.COMPLETE }
                    MediaCaptionFrame(
                        presentation = messageBubblePresentation(deleted = false, mine = false),
                        highlighted = false,
                        mine = false,
                        mentionedSelf = false,
                        mentionedYouLabel = "Mentioned you",
                        alignEnd = false,
                        contentModifier = Modifier.animateTranscriptFooter(sharedFooter),
                        media = { VoiceAndTranscript(state.takeIf { footerTranscript == null }) },
                        caption = {
                            if (footerTranscript != null) {
                                AudioTranscriptWithFooter(footerTranscript) { VoiceTimestamp() }
                            } else {
                                VoiceTimestamp(Modifier.fillMaxWidth())
                            }
                        },
                    )
                } else {
                    MessageBubbleFrame(
                        presentation = messageBubblePresentation(deleted = false, mine = false),
                        highlighted = false,
                        mine = false,
                        mentionedSelf = false,
                        mentionedYouLabel = "Mentioned you",
                    ) {
                        VoiceAndTranscript(state)
                    }
                }
            }
            VoiceSideDiscs(state, Modifier.alignBy { it.measuredHeight }, onToggle)
        }
    }

    /** The transcribe disc, above a translate disc that is on once the transcript is translated. */
    @Composable
    private fun VoiceSideDiscs(
        state: AudioTranscriptUi?,
        modifier: Modifier,
        onToggle: (Boolean) -> Unit,
    ) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(MessageSideDiscSpacing),
        ) {
            AudioTranscribeDisc(
                on = state != null,
                working = state?.phase == AudioTranscriptPhase.WORKING,
                enabled = true,
                onToggle = onToggle,
                modifier = Modifier.width(MessageTranslationToggleSlotWidth),
            )
            if (state?.translated == true) {
                MessageSideDisc(
                    on = true,
                    description = "Translate",
                    onToggle = {},
                    modifier = Modifier.width(MessageTranslationToggleSlotWidth),
                ) { MessageSideDiscIcon(R.drawable.ic_translate) }
            }
        }
    }

    @Composable
    private fun VoiceTimestamp(modifier: Modifier = Modifier) {
        MessageInlineFooter(
            timeText = VOICE_TIMESTAMP,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            showStatus = false,
            status = MessageStatus.Received,
            editedLabel = null,
            onEditedClick = null,
            modifier = modifier,
        )
    }

    @Composable
    private fun VoiceAndTranscript(state: AudioTranscriptUi?) {
        VoiceRecording()
        AudioTranscriptBody(state = state, onRetry = {}, onGetProvider = {})
    }

    @Composable
    private fun VoiceRecording() {
        VoiceAttachmentContent(
            loading = false,
            failed = false,
            startDownload = false,
            localFileAvailable = true,
            isPlaying = false,
            isPaused = false,
            activePositionMs = 0,
            activeDurationMs = 0,
            totalDurationMs = 14_000,
            progressFraction = 0f,
            outgoing = false,
            onLongPress = {},
            onActionClick = {},
        )
    }

    private fun completed(): AudioTranscriptUi =
        AudioTranscriptUi(
            AudioTranscriptPhase.COMPLETE,
            "The train leaves at ten. I will meet you by the station entrance.",
        )

    /** The same recording after its transcript was translated for display. */
    private fun translated(): AudioTranscriptUi =
        AudioTranscriptUi(
            AudioTranscriptPhase.COMPLETE,
            "Der Zug fährt um zehn. Ich warte am Eingang des Bahnhofs auf dich.",
            translated = true,
        )

    private enum class Appearance { LIGHT, DARK, AMOLED_RTL }

    private enum class TranscriptPlacement { BODY, SEPARATE_FOOTER, SHARED_FOOTER }

    private companion object {
        const val FRAME = "audio.transcription.frame"
        const val MESSAGE = "m1"
        const val ATTACHMENT = "m1:0:1"
        const val VOICE_TIMESTAMP = "10:24"
        const val TIMEOUT_MS = 10_000L
    }
}
