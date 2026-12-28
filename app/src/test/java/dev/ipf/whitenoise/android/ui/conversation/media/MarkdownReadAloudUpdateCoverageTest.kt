package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.CompositionData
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
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.TtsActiveLeaves
import dev.ipf.whitenoise.android.ui.TtsLeafHighlight
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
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
import kotlin.math.abs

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
    private var composition: CompositionData? = null

    /** The next word runs its own paragraph, and the next sentence runs only the two paragraphs it moves between. */
    @Test
    fun spokenWordRunsOnlyTheParagraphsWhoseHighlightChanges() {
        mountReader()

        assertEquals("next word", 1, paragraphRuns { state = speaking(sentence = 0, word = "number") })
        assertEquals("next sentence", 2, paragraphRuns { state = speaking(sentence = 1, word = "Paragraph") })
        assertHighlighted(1)
        assertEquals("pausing", 0, paragraphRuns { state = paused(sentence = 1, word = "Paragraph") })
    }

    /**
     * A word asks only the paragraph being read for its highlight, and a sentence only the two it moves between. On a
     * phone, asking all of them took longer than a frame even though none ran again.
     */
    @Test
    fun spokenWordAsksOnlyTheParagraphsItConcerns() {
        val asked = mutableListOf<String>()
        var spoken by mutableStateOf(CountingResolver(sentence = 0, asked))
        composeRule.setThemed {
            Column { MarkdownMessageBody(requireNotNull(preview.markdownDocument), ttsLeafHighlightResolver = spoken) }
        }
        composeRule.waitForIdle()

        asked.clear()
        composeRule.runOnIdle { spoken = CountingResolver(sentence = 0, asked) }
        composeRule.waitForIdle()
        assertEquals("next word", setOf("b0"), asked.toSet())

        asked.clear()
        composeRule.runOnIdle { spoken = CountingResolver(sentence = 1, asked) }
        composeRule.waitForIdle()
        assertEquals("next sentence", setOf("b1"), asked.toSet())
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

    /**
     * Starting and stopping keep every paragraph's composition groups. On a phone, adding, removing or swapping one in
     * each paragraph of a long document froze the page for seconds, because each change walks the whole page.
     */
    @Test
    fun startingToReadKeepsTheStructureOfThePage() {
        state = TtsState.Idle()
        mountBody()
        val silent = groupKeys()

        state = speaking(sentence = 0, word = "Paragraph")
        awaitActions()
        assertHighlighted(0)
        assertStructureKept(silent, groupKeys())

        state = TtsState.Idle()
        composeRule.waitForIdle()
        assertStructureKept(silent, groupKeys())
    }

    /** Mounts the reader while its first sentence is spoken, and waits for the sentence index. */
    private fun mountReader() {
        mountBody()
        awaitActions()
        assertHighlighted(0)
    }

    /** Waits until the document's sentences can be chosen. */
    private fun awaitActions() {
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { requireNotNull(ui).sentenceActions !== TtsSentenceActions.Idle }
        composeRule.waitForIdle()
    }

    /** How often each kind of composition group occurs in the mounted page. */
    private fun groupKeys(): Map<Any, Int> =
        composeRule.runOnIdle {
            allGroupKeys(requireNotNull(composition)).groupingBy { it }.eachCount()
        }

    /** No kind of group appeared or disappeared once per paragraph. */
    private fun assertStructureKept(
        before: Map<Any, Int>,
        after: Map<Any, Int>,
    ) {
        val changes = (before.keys + after.keys).associateWith { (after[it] ?: 0) - (before[it] ?: 0) }
        assertEquals(emptyMap<Any, Int>(), changes.filterValues { abs(it) >= PARAGRAPHS / 2 })
    }

    /** Mounts the reader's own body and speech presentation. */
    private fun mountBody() {
        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))
        composeRule.setThemed {
            composition = currentComposer.compositionData
            val selection =
                rememberTextAttachmentSelectionController(candidate, TextAttachmentReaderState.Ready(preview))
            val scroll = rememberScrollState()
            val playback = TextAttachmentPlayback(entry, state, prepared, { true }, { _, _ -> null }, {})
            val speech = rememberTextAttachmentTtsUi(playback, selection, scroll)
            ui = speech
            Column(speech.viewportModifier.verticalScroll(scroll)) {
                TextAttachmentSelectableContent(preview, selection, null, null, {}, speech)
            }
        }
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

    /** Highlights all of paragraph [sentence] and records in [asked] every leaf that looks its highlight up. */
    private class CountingResolver(
        sentence: Int,
        private val asked: MutableList<String>,
    ) : TtsLeafHighlightResolver,
        TtsActiveLeaves {
        override val activeLeafIds = setOf("b$sentence", "b$sentence/n0")

        /** Records the question and answers it for the spoken paragraph. */
        override fun invoke(
            leafId: String,
            renderedText: String,
        ): TtsLeafHighlight? {
            asked += leafId
            return TtsLeafHighlight(listOf(renderedText.indices), null).takeIf { leafId in activeLeafIds }
        }
    }

    private companion object {
        const val PARAGRAPHS = 250
    }
}

/** The keys of [data]'s groups and of those nested in them. */
private fun allGroupKeys(data: CompositionData): List<Any> =
    data.compositionGroups.flatMap { group ->
        listOf(group.key) + allGroupKeys(group)
    }
