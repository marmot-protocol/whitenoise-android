package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.bodyTextNodes
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.diagnosticLog
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.shownText
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalReaderPreparationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Opening a plain-text file measures the first screen and a small margin, however long the file is (#6475). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TextReaderFirstLayoutCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val held = LongPlainTextFixtures.HeldDispatcher()
    private var text by mutableStateOf("")

    /** The first frame measures the same text for a short log and for one near the 512 KiB preview limit. */
    @Test
    fun firstLayoutDoesNotGrowWithOffscreenLines() {
        val small = diagnosticLog(64 * 1024)
        val large = diagnosticLog(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES)
        assertTrue(large.length > TEXT_ATTACHMENT_PREVIEW_MAX_BYTES - 1024 && large.startsWith(small))
        open(small)
        val first = measuredCharacters()
        assertFirstScreenIsFilled()
        open(large)
        assertEquals(first, measuredCharacters())
        assertTrue("measured $first characters", first <= FIRST_LAYOUT_LIMIT)
        assertFirstScreenIsFilled()
    }

    /** One huge line, such as minified JSON or base64, is bounded in the same way. */
    @Test
    fun firstLayoutIsBoundedForOneVeryLongLine() {
        for (line in listOf("{\"key\":12345,\"other\":true},", "QUJDREVGR0hJSktM", "word and another ")) {
            open(line.repeat(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES / line.length))
            assertTrue("measured ${measuredCharacters()}", measuredCharacters() <= FIRST_LAYOUT_LIMIT)
            assertFirstScreenIsFilled()
        }
    }

    /** The rest follows in later frames, a bounded piece at a time, until every line can be reached. */
    @Test
    fun laterFramesMeasureTheRestABoundedPieceAtATime() {
        val source = diagnosticLog(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES)
        open(source)
        composeRule.runOnUiThread { held.runAll() }
        var measured = measuredCharacters()
        var frames = 0
        while (shownText().length < source.length && frames < 1_000) {
            composeRule.mainClock.advanceTimeByFrame()
            val next = measuredCharacters()
            assertTrue("one frame measured ${next - measured} more", next - measured <= FRAME_LIMIT)
            measured = next
            frames++
        }
        assertEquals(source, shownText())
    }

    /** A Windows line end at the end of a slice shows no empty line of its own. */
    @Test
    fun aWindowsLineEndBetweenSlicesShowsNoEmptyText() {
        open("x".repeat(4_096) + "\r\n" + "y".repeat(5_000))
        val shown = composeRule.bodyTextNodes().map { it.shownText() }
        assertTrue(shown.size > 1)
        assertTrue(shown.none(String::isBlank))
    }

    /** A file that already fits the first layout stays one unchanged text. */
    @Test
    fun shortFilesStayOneText() {
        for (source in listOf("First sentence. Second sentence.", diagnosticLog(8 * 1024))) {
            open(source)
            assertEquals(listOf(source), composeRule.bodyTextNodes().map { it.shownText() })
        }
    }

    /** Opens [source] as a new reader and stops after its first frame, with background preparation held. */
    private fun open(source: String) {
        val opened = text.isNotEmpty()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { text = source }
        if (!opened) {
            composeRule.setThemed {
                CompositionLocalProvider(LocalReaderPreparationDispatcher provides held) {
                    key(text) {
                        TextAttachmentReaderScreen(
                            candidate = LongPlainTextFixtures.candidate,
                            state = LongPlainTextFixtures.ready(text),
                            onDismiss = {},
                            onRetry = {},
                            onCopy = {},
                            onReadAloud = {},
                            onOpenExternal = {},
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** The text laid out so far, for a file whose slices all end at a newline. */
    private fun shownText(): String = composeRule.bodyTextNodes().joinToString("\n") { it.shownText() }

    /** How much text the reader has measured so far. */
    private fun measuredCharacters(): Int = composeRule.bodyTextNodes().sumOf { it.shownText().length }

    /** The first frame has no empty space under the text, and starts at the top of the file. */
    private fun assertFirstScreenIsFilled() {
        val last = composeRule.bodyTextNodes().last()
        val screen = composeRule.onNodeWithTag(TEXT_ATTACHMENT_READER_TAG).fetchSemanticsNode()
        assertTrue(last.positionInRoot.y + last.size.height >= screen.size.height)
        val scroll =
            composeRule
                .onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG)))
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, scroll.value())
    }

    private companion object {
        /** About three phone screens of prose, or one dense tablet screen. */
        const val FIRST_LAYOUT_LIMIT = 8 * 1024
        const val FRAME_LIMIT = 4 * 1024
    }
}
