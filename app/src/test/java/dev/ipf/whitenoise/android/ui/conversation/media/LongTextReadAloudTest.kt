package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.audio.tts.SessionHarness
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.bodyTextNodes
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.candidate
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.ready
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.shownText
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Read Aloud highlights, follows and seeks at the right place of a file that is laid out in slices (#6475). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class LongTextReadAloudTest {
    @get:Rule val composeRule = createComposeRule()
    private val harness = SessionHarness(TestScope())
    private val owner = TextAttachmentSpeechOwner(harness.controller, { true }, { true })
    private val entry = textAttachmentTtsEntry(ready(SOURCE).preview, "alice", "Alice", "message", 0)
    private var opened by mutableStateOf(true)

    /** The spoken sentence is highlighted in the slice that shows it, and scrolled into view. */
    @Test
    fun followsAndHighlightsASentenceInALaterSlice() {
        openReader()
        assertHighlighted(0)
        for (sentence in listOf(150, 300, 20)) {
            seek(sentence)
            assertHighlighted(sentence)
        }
    }

    /** Reopening a paused file starts at the top, then returns to the paused sentence once its slice is laid out. */
    @Test
    fun reopeningAPausedFileReturnsToItsSentence() {
        openReader()
        seek(300)
        assertHighlighted(300)
        composeRule.runOnIdle {
            harness.controller.pause()
            opened = false
        }
        val spoken = harness.spokenTexts().size
        composeRule.runOnIdle { opened = true }
        assertHighlighted(300)
        assertEquals(spoken, harness.spokenTexts().size)
    }

    /** A double tap in a later slice seeks to the sentence under the finger. */
    @Test
    fun doubleTapInALaterSliceSeeksToItsSentence() {
        openReader()
        seek(300)
        assertHighlighted(300)
        val (slice, layout) = highlightedSlice()
        val offset = slice.shownText().indexOf(sentence(303)) + 4
        val body = composeRule.onNodeWithTag(TEXT_ATTACHMENT_READER_BODY_TAG)
        val position =
            slice.positionInRoot + layout.getBoundingBox(offset).center - body.fetchSemanticsNode().boundsInRoot.topLeft
        body.performTouchInput {
            down(position)
            up()
            advanceEventTime((viewConfiguration.doubleTapMinTimeMillis + viewConfiguration.doubleTapTimeoutMillis) / 2)
            down(position)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(
            303,
            harness.controller.state.value.passage
                ?.sentenceIndex,
        )
    }

    /** Opens the reader on [SOURCE] while it is read aloud. */
    private fun openReader() {
        assertTrue(entry.visibleLeaves.size > 3)
        harness.speakEntries(listOf(entry))
        composeRule.setThemed {
            val state by harness.controller.state.collectAsState()
            if (opened) {
                TextAttachmentReaderScreen(
                    candidate = candidate,
                    state = ready(SOURCE),
                    onDismiss = {},
                    onRetry = {},
                    onCopy = {},
                    onReadAloud = {},
                    onOpenExternal = {},
                    playback = owner.playback(entry, state) {},
                )
            }
        }
    }

    /** Moves the shared session to [sentence]. */
    private fun seek(sentence: Int) {
        composeRule.runOnIdle { harness.controller.seekToSentence(entry.messageIdHex, sentence, entry.projectionId) }
    }

    /** Waits until exactly the words of sentence [index] are highlighted, and on screen. */
    private fun assertHighlighted(index: Int) {
        composeRule.waitUntil(10_000) { highlightedText() == sentence(index) && highlightTop() in visibleRange() }
        composeRule.waitForIdle()
        assertEquals(sentence(index), highlightedText())
    }

    /** The highlighted characters, or null while there are none. */
    private fun highlightedText(): String? =
        composeRule
            .bodyTextNodes()
            .mapNotNull { node ->
                node.config.getOrNull(TtsReadAloudSentenceHighlightRangeKey)?.let { node.shownText().substring(it) }
            }.singleOrNull()

    /** The one slice with a highlight, and its layout. */
    private fun highlightedSlice(): Pair<SemanticsNode, TextLayoutResult> {
        val slice = composeRule.bodyTextNodes().single { TtsReadAloudSentenceHighlightRangeKey in it.config }
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.runOnIdle {
            slice.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        }
        return slice to layouts.single()
    }

    /** Where the highlighted sentence starts on screen. */
    private fun highlightTop(): Float {
        val (slice, layout) = highlightedSlice()
        val start = slice.config[TtsReadAloudSentenceHighlightRangeKey].first
        return slice.positionInRoot.y + layout.getBoundingBox(start).top
    }

    /** The part of the screen the reader scrolls in. */
    private fun visibleRange(): ClosedFloatingPointRange<Float> {
        val scrolling = hasScrollAction() and hasAnyDescendant(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG))
        val bounds = composeRule.onNode(scrolling).fetchSemanticsNode().boundsInRoot
        return bounds.top - 1f..bounds.bottom
    }

    private companion object {
        /** Line [index] of the file, which is also sentence [index]. */
        fun sentence(index: Int) = "Sentence number $index is on a line of its own."

        val SOURCE = (0 until 400).joinToString("\n", transform = ::sentence)
    }
}
