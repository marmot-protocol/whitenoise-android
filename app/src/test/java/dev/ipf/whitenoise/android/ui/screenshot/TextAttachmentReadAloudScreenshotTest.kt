package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.SessionHarness
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.conversation.media.TEXT_ATTACHMENT_READER_BODY_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.TEXT_ATTACHMENT_READER_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderState
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentSpeechOwner
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentTtsEntry
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudHighlightRangeKey
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import dev.ipf.whitenoise.android.ui.conversation.messages.preparedHitFromRenderedHit
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

@Config(qualifiers = "w360dp-h780dp-mdpi")
class TextAttachmentReadAloudScreenshotTest : ShotsComposeV2Test() {
    private val harness = SessionHarness(TestScope())
    private var showReader by mutableStateOf(true)
    private var sourceCurrent by mutableStateOf(true)
    private val speechOwner = TextAttachmentSpeechOwner(harness.controller, { sourceCurrent }, { true })

    /** Pins active Markdown sentence and word highlighting in the light theme. */
    @Test fun markdownActiveSentenceAndWordLight() {
        render(markdownPreview)
        assertHighlights("First sentence. Second sentence.")
        capture("text_attachment_read_aloud_markdown_light.png")
    }

    @Test fun markdownActiveSentenceAndWordAmoled() {
        render(markdownPreview, amoled = true)
        assertHighlights("First sentence. Second sentence.")
        capture("text_attachment_read_aloud_markdown_amoled.png")
    }

    /** Pins active plain-text highlighting at large font scale with RTL chrome. */
    @Test fun plainTextActiveSentenceLargeRtl() {
        render(plainPreview, rtl = true, fontScale = 1.6f)
        assertHighlights(plainPreview.text)
        capture("text_attachment_read_aloud_plain_large_rtl.png")
    }

    /** Body seeking preserves the queue; the toolbar explicitly starts at the document top. */
    @Test fun plainDoubleTapSeeksTheExistingSessionAndToolbarStartsAtTop() {
        render(plainPreview)
        val session = harness.controller.state.value.sessionId
        doubleTap("Second")
        assertEquals(1, harness.controller.state.value.sentenceIndexWithinMessage)
        assertEquals(session, harness.controller.state.value.sessionId)
        composeRule.onNodeWithContentDescription(string(R.string.read_aloud)).performClick()
        assertEquals(0, harness.controller.state.value.sentenceIndexWithinMessage)
        assertTrue(harness.controller.state.value.sessionId != session)
    }

    /** A secondary double-click also seeks inside the full-screen reader's existing session. */
    @Test fun secondaryDoubleClickSeeksTheExistingReaderSession() {
        render(plainPreview)
        val session = harness.controller.state.value.sessionId
        doubleTap("Second", secondaryMouse = true)
        assertEquals(1, harness.controller.state.value.sentenceIndexWithinMessage)
        assertEquals(session, harness.controller.state.value.sessionId)
    }

    /** Markdown hits use rendered leaf coordinates rather than raw markup offsets. */
    @Test fun markdownDoubleTapUsesRenderedSentenceCoordinates() {
        render(markdownPreview)
        val session = harness.controller.state.value.sessionId
        doubleTap("Second")
        assertEquals(1, harness.controller.state.value.sentenceIndexWithinMessage)
        assertEquals(session, harness.controller.state.value.sessionId)
    }

    /** An explicit inactive-reader tap starts at its mapped sentence, never a guessed top fallback. */
    @Test fun inactiveDoubleTapStartsAtTheTappedSentenceInsteadOfTheTop() {
        render(plainPreview)
        composeRule.runOnIdle { harness.controller.stop() }
        doubleTap("Second")
        assertEquals(1, harness.controller.state.value.sentenceIndexWithinMessage)
    }

    /** Returning to a paused reader restores highlighting without another speech submission. */
    @Test fun closeAndReturnRestoresPausedHighlightWithoutRestartingSpeech() {
        render(markdownPreview)
        composeRule.runOnIdle {
            harness.controller.pause()
            showReader = false
        }
        val session = harness.controller.state.value.sessionId
        val spoken = harness.spokenTexts().size
        composeRule.runOnIdle { showReader = true }
        assertHighlights("First sentence. Second sentence.")
        assertEquals(session, harness.controller.state.value.sessionId)
        assertEquals(spoken, harness.spokenTexts().size)
        capture("text_attachment_read_aloud_paused_return.png")
    }

    /** A revoked source cannot control speech through stale gestures. */
    @Test fun revokedSourceDoubleTapCannotSeekOrRestart() {
        render(plainPreview)
        val spoken = harness.spokenTexts().size
        composeRule.runOnIdle { sourceCurrent = false }
        doubleTap("Second")
        assertEquals(spoken, harness.spokenTexts().size)
    }

    /** Text selection removes competing highlights but leaves intentional shared playback running. */
    @Test fun selectionSuppressesHighlightWithoutStoppingSharedSpeech() {
        render(plainPreview)
        val session = harness.controller.state.value.sessionId
        composeRule.onNodeWithText(plainPreview.text).performTouchInput { longClick() }
        composeRule
            .onNodeWithText(plainPreview.text, useUnmergedTree = true)
            .assert(SemanticsMatcher.keyNotDefined(TtsReadAloudSentenceHighlightRangeKey))
        assertEquals(session, harness.controller.state.value.sessionId)
    }

    /** Direct dragging suspends follow for the current passage; later progression reveals the next sentence. */
    @Test fun manualDragKeepsBrowsingUntilExplicitResume() {
        val longPreview = plainPreview.copy(text = (1..60).joinToString("\n\n") { "Sentence number $it continues." })
        render(longPreview)
        composeRule
            .onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG)))
            .performTouchInput { swipeUp() }
        composeRule.onNodeWithContentDescription(string(R.string.tts_resume_follow)).assertIsDisplayed()
        composeRule.runOnIdle { harness.engine.complete(0) }
        composeRule.onNodeWithContentDescription(string(R.string.tts_resume_follow)).assertIsDisplayed().performClick()
        composeRule.onNodeWithContentDescription(string(R.string.tts_resume_follow)).assertDoesNotExist()
    }

    /** Repeated same-reader progression must finish a reveal rather than cancel a claimed request. */
    @Test fun successiveOffscreenSentencesFinishTheirProductionReaderReveal() {
        val preview = plainPreview.copy(text = (1..60).joinToString("\n\n") { "Sentence number $it continues." })
        render(preview)
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
        val session = harness.controller.state.value.sessionId
        val scrolling = hasScrollAction() and hasAnyDescendant(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG))

        fun scrollOffset() =
            composeRule
                .onNode(scrolling)
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .value()
        for (sentence in listOf(30, 45)) {
            val previous = scrollOffset()
            composeRule.runOnIdle {
                harness.controller.seekToSentence(entry.messageIdHex, sentence, entry.projectionId)
            }
            composeRule.waitUntil(5_000) { scrollOffset() > previous }
            composeRule.onNodeWithContentDescription(string(R.string.tts_resume_follow)).assertDoesNotExist()
            assertEquals(session, harness.controller.state.value.sessionId)
            assertEquals(
                sentence,
                harness.controller.state.value.passage
                    ?.sentenceIndex,
            )
        }
    }

    private fun render(
        preview: TextAttachmentPreview,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
        harness.speakEntries(listOf(entry))
        composeRule.setContent {
            val state by harness.controller.state.collectAsState()
            val leaf = if (preview.markdownDocument == null) "plain" else "b0/n0/n0"
            val wordState =
                when (val current = state) {
                    is TtsState.Speaking ->
                        current.copy(
                            passage = current.passage?.copy(visibleWord = listOf(TtsVisibleTextSpan(leaf, 0, 5))),
                        )
                    else -> state
                }
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = fontScale,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                if (showReader) readerSurface(preview, entry, wordState)
            }
        }
        composeRule.waitForIdle()
    }

    @Composable
    private fun readerSurface(
        preview: TextAttachmentPreview,
        entry: TtsSpeakableEntry,
        state: TtsState,
    ) {
        Surface(color = MaterialTheme.colorScheme.background) {
            TextAttachmentReaderScreen(
                candidate = preview.candidate,
                state = TextAttachmentReaderState.Ready(preview),
                onDismiss = { showReader = false },
                onRetry = {},
                onCopy = {},
                onReadAloud = { harness.speakEntries(listOf(entry)) },
                onOpenExternal = {},
                playback =
                    speechOwner.playback(entry, state) { hit ->
                        runBlocking {
                            harness.controller.speakAsync(
                                listOf(entry),
                                Locale.US,
                                startRenderedHit = preparedHitFromRenderedHit(entry, hit),
                                isCurrent = { sourceCurrent },
                            ) { true }
                        }
                    },
            )
        }
    }

    /** Requires a sentence highlight and, while speaking, the fixture's current word highlight. */
    private fun assertHighlights(text: String) {
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(TtsReadAloudSentenceHighlightRangeKey))
        if (harness.controller.state.value is TtsState.Speaking) {
            composeRule
                .onNodeWithText(text, useUnmergedTree = true)
                .assert(SemanticsMatcher.expectValue(TtsReadAloudHighlightRangeKey, 0 until 5))
        }
    }

    private fun doubleTap(
        word: String,
        secondaryMouse: Boolean = false,
    ) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = composeRule.onNodeWithText(word, substring = true, useUnmergedTree = true)
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val position =
            layout
                .getBoundingBox(
                    layout.layoutInput.text.text
                        .indexOf(word) + 2,
                ).center
        if (secondaryMouse) {
            node.performMouseInput {
                rightClick(position)
                val tapDelay = (viewConfiguration.doubleTapMinTimeMillis + viewConfiguration.doubleTapTimeoutMillis) / 2
                advanceEventTime(tapDelay)
                rightClick(position)
            }
        } else {
            node.performTouchInput {
                down(position)
                up()
                val tapDelay = (viewConfiguration.doubleTapMinTimeMillis + viewConfiguration.doubleTapTimeoutMillis) / 2
                advanceEventTime(tapDelay)
                down(position)
                up()
            }
        }
        composeRule.waitForIdle()
    }

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TEXT_ATTACHMENT_READER_TAG).captureRoboImage("src/test/snapshots/$name")
    }

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    private companion object {
        val plainPreview =
            TextAttachmentPreview(
                TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText),
                "First sentence. Second sentence.",
            )
        val markdownPreview =
            plainPreview.copy(
                candidate = TextAttachmentCandidate("notes.md", "text/markdown", TextAttachmentFormat.Markdown),
                text = "**First sentence.** Second sentence.",
                markdownDocument = mdParagraphDoc(mdStrong("First sentence."), mdText(" Second sentence.")),
            )
    }
}
