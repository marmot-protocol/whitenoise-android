package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.prepareSpeech
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import dev.ipf.whitenoise.android.ui.countComposableRuns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/** A spoken word in a long Markdown attachment updates only the paragraphs whose highlight changes (#5955). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class MarkdownReadAloudUpdateCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    private val candidate = TextAttachmentCandidate("notes.md", "text/markdown", TextAttachmentFormat.Markdown)
    private val paragraphs = List(PARAGRAPHS) { "Paragraph number $it." }
    private val preview =
        TextAttachmentPreview(
            candidate,
            paragraphs.joinToString("\n\n"),
            markdownDocumentOf(
                *paragraphs
                    .map { MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(it))) }
                    .toTypedArray(),
            ),
        )
    private val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
    private var state by mutableStateOf<TtsState>(speaking(sentence = 0, word = "Paragraph"))
    private var ui: TextAttachmentTtsUi? = null

    /** The next word runs its own paragraph, and the next sentence runs only the two paragraphs it moves between. */
    @Test
    fun spokenWordRunsOnlyTheParagraphsWhoseHighlightChanges() {
        mountReader()

        assertEquals("next word", 1, paragraphRuns { state = speaking(sentence = 0, word = "number") })
        assertEquals("next sentence", 2, paragraphRuns { state = speaking(sentence = 1, word = "Paragraph") })
        assertHighlighted(1)
        assertEquals("pausing", 0, paragraphRuns { state = paused(sentence = 1, word = "Paragraph") })
    }

    /** The next sentence is measured and followed although its paragraph reported its layout long before. */
    @Test
    fun followingContinuesInParagraphsThatDoNotRunAgain() {
        mountReader()
        state = speaking(sentence = 1, word = "Paragraph")
        composeRule.waitForIdle()
        assertFalse("a visible sentence needs no way back to it", requireNotNull(ui).showResumeFollow)

        state = speaking(sentence = PARAGRAPHS - 1, word = "Paragraph")
        composeRule.waitUntil(5_000) { !requireNotNull(ui).showResumeFollow }
        assertHighlighted(PARAGRAPHS - 1)
    }

    /** Mounts the reader's own body and speech presentation, and waits for the sentence index. */
    private fun mountReader() {
        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))
        var actions: TtsSentenceActions? = null
        composeRule.setThemed {
            val selection =
                rememberTextAttachmentSelectionController(candidate, TextAttachmentReaderState.Ready(preview))
            val scroll = rememberScrollState()
            val playback = TextAttachmentPlayback(entry, state, prepared, { true }, { _, _ -> null }, {})
            val speech = rememberTextAttachmentTtsUi(playback, selection, scroll)
            ui = speech
            actions = speech.sentenceActions
            Column(speech.viewportModifier.verticalScroll(scroll)) {
                TextAttachmentSelectableContent(preview, selection, null, null, {}, speech)
            }
        }
        composeRule.waitUntil(5_000) { actions != null }
        composeRule.waitForIdle()
        assertHighlighted(0)
    }

    /** Counts paragraph text runs caused by [change]. */
    private fun paragraphRuns(change: () -> Unit): Int =
        countComposableRuns("MarkdownBodyText") {
            composeRule.runOnIdle(change)
            composeRule.waitForIdle()
        }

    /** Only the paragraph of the spoken [sentence] carries the sentence highlight. */
    private fun assertHighlighted(sentence: Int) {
        val highlighted = SemanticsMatcher.keyIsDefined(TtsReadAloudSentenceHighlightRangeKey)
        val nodes = composeRule.onAllNodes(highlighted, useUnmergedTree = true).fetchSemanticsNodes()
        val expected = composeRule.onNodeWithText(paragraphs[sentence], useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(listOf(expected.id), nodes.map { it.id })
    }

    /** Playback at [word] in paragraph [sentence]. Each paragraph is one sentence. */
    private fun speaking(
        sentence: Int,
        word: String,
    ): TtsState =
        TtsState.Speaking(
            sessionId = 1L,
            chunkIndex = sentence,
            chunkCount = PARAGRAPHS,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = sentence,
            sentenceCountWithinMessage = PARAGRAPHS,
            messagePreview = "",
            passage = passageAt(sentence, word),
        )

    /** The same position as [speaking], paused. */
    private fun paused(
        sentence: Int,
        word: String,
    ): TtsState =
        TtsState.Paused(
            sessionId = 1L,
            chunkIndex = sentence,
            chunkCount = PARAGRAPHS,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = sentence,
            sentenceCountWithinMessage = PARAGRAPHS,
            messagePreview = "",
            passage = passageAt(sentence, word),
        )

    /** The spoken passage as the speech queue reports it. */
    private fun passageAt(
        sentence: Int,
        word: String,
    ): TtsPassage {
        val start = paragraphs[sentence].indexOf(word)
        val span = TtsVisibleTextSpan("b$sentence/n0", start, start + word.length)
        return TtsPassage(entry.messageIdHex, sentence, entry.projectionId, visibleWord = listOf(span))
    }

    private companion object {
        const val PARAGRAPHS = 250
    }
}
