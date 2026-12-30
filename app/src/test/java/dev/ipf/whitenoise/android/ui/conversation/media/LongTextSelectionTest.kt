package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.bodyTextNodes
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.candidate
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.diagnosticLog
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.ready
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.shownText
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalReaderPreparationDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native selection and copy treat a long plain-text file as one text, although it is laid out in slices (#6475). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class LongTextSelectionTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scroll = ScrollState(0)
    private lateinit var selection: TextAttachmentSelectionController

    /** Selecting everything returns the loaded file itself, for a log and for one line without any newline. */
    @Test
    fun selectingEverythingReturnsTheLoadedFile() {
        val source = diagnosticLog(60 * 1024) + "{\"key\":12345,\"other\":true},".repeat(1_000)
        showBody(source)
        longPressFirstWord()
        composeRule.runOnIdle { selection.selectionState.selectAll() }
        composeRule.runOnIdle { assertEquals(source, selection.selectedText("")) }
        assertEquals(source, nativeCopy())
    }

    /** A range over several slices keeps every character, also after its slices are scrolled far off screen. */
    @Test
    fun rangeAcrossSlicesSurvivesScrollingAway() {
        val source = diagnosticLog(60 * 1024)
        showBody(source)
        longPressFirstWord()
        val slices = composeRule.bodyTextNodes().map { it.shownText() }
        // Native offsets count the slices without the newlines between them.
        val end = slices.take(3).sumOf { it.length } + 40
        composeRule.runOnIdle { selection.selectionState.select(TextRange(12, end)) }
        val expected = source.substring(12, end + 3)
        composeRule.runOnIdle { assertEquals(expected, selection.selectedText("")) }
        composeRule.runOnIdle { runBlocking { scroll.scrollTo(scroll.maxValue) } }
        composeRule.runOnIdle { assertEquals(expected, selection.selectedText("")) }
        composeRule.runOnIdle { runBlocking { scroll.scrollTo(0) } }
        assertEquals(expected, nativeCopy())
    }

    /** A long press while the rest of the file is still being added selects at once, and the selection stays. */
    @Test
    fun selectionStaysWhileTheRestOfTheFileIsAdded() {
        val held = LongPlainTextFixtures.HeldDispatcher()
        val source = diagnosticLog(200 * 1024)
        showBody(source, held)
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { held.runAll() }
        composeRule.mainClock.advanceTimeByFrame()
        val top = composeRule.bodyTextNodes().first().positionInWindow + Offset(12f, 12f)
        composeRule.runOnIdle { assertTrue(selection.requestSelection(top)) }
        repeat(FRAMES_TO_SELECT) { composeRule.mainClock.advanceTimeByFrame() }
        // runOnIdle also lays out the newest slice, which a device has done before it handles input.
        composeRule.runOnIdle {
            assertEquals(null, selection.pendingPosition)
            assertEquals("2026", selection.selectedText(""))
            selection.selectionState.select(TextRange(12, 5_000))
        }
        composeRule.mainClock.advanceTimeByFrame()
        val expected = composeRule.runOnIdle { selection.selectedText("") }
        assertTrue(expected.length >= 4_988 && source.contains(expected))
        val before = composeRule.bodyTextNodes().size
        assertTrue(composeRule.bodyTextNodes().sumOf { it.shownText().length } < source.length / 2)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertTrue(composeRule.bodyTextNodes().size > before)
        composeRule.runOnIdle { assertEquals(expected, selection.selectedText("")) }
    }

    /** A selection made on the first lines stays when the prepared text, with its emoji codes marked, arrives. */
    @Test
    fun selectionStaysWhenPreparationEnds() {
        val held = LongPlainTextFixtures.HeldDispatcher()
        val source = "2026 :marmot: " + diagnosticLog(30 * 1024)
        val selected = "2026 :marmot: 2026"
        val marked = EmojiShortcodes.annotate(AnnotatedString(source))
        assertTrue(marked.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, selected.length).isNotEmpty())
        showBody(source, held)
        longPressFirstWord()
        composeRule.runOnIdle { selection.selectionState.select(TextRange(0, selected.length)) }
        val before = composeRule.bodyTextNodes().size
        composeRule.runOnIdle { held.runAll() }
        composeRule.waitForIdle()
        assertTrue(composeRule.bodyTextNodes().size > before)
        composeRule.runOnIdle { assertEquals(selected, selection.selectedText("")) }
        assertEquals(selected, nativeCopy())
    }

    /** Copy without a selection copies the whole file at once, even while only its first lines are laid out. */
    @Test
    fun unselectedCopyIsTheWholeFileBeforeItIsLaidOut() {
        val source = diagnosticLog(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES)
        var copied = ""
        composeRule.setThemed {
            CompositionLocalProvider(LocalReaderPreparationDispatcher provides LongPlainTextFixtures.HeldDispatcher()) {
                TextAttachmentReaderScreen(
                    candidate = candidate,
                    state = ready(source),
                    onDismiss = {},
                    onRetry = {},
                    onCopy = { copied = it },
                    onReadAloud = {},
                    onOpenExternal = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.copy_text)).performClick()
        assertEquals(source, copied)
    }

    /** Another file starts without the previous file's selection, and with its own text. */
    @Test
    fun anotherFileOpensWithoutTheSelection() {
        val first = diagnosticLog(30 * 1024)
        val second = "Another file. ".repeat(2_000)
        var text by mutableStateOf(first)
        composeRule.setThemed {
            val other = candidate.copy(displayName = "file-${text.length}.log")
            selection = rememberTextAttachmentSelectionController(other, ready(text))
            Column(Modifier.testTag(TEXT_ATTACHMENT_READER_BODY_TAG).verticalScroll(scroll)) {
                TextAttachmentSelectableContent(ready(text).preview, selection, null, null, {})
            }
        }
        longPressFirstWord()
        composeRule.runOnIdle { assertTrue(selection.active) }
        composeRule.runOnIdle { text = second }
        composeRule.runOnIdle { assertFalse(selection.active) }
        composeRule.waitUntil(10_000) { composeRule.bodyTextNodes().sumOf { it.shownText().length } == second.length }
        assertEquals(second, composeRule.bodyTextNodes().joinToString("") { it.shownText() })
    }

    /** Shows the reader body of [source] under one scroll container, as the reader screen does. */
    private fun showBody(
        source: String,
        held: LongPlainTextFixtures.HeldDispatcher? = null,
    ) {
        composeRule.setThemed {
            CompositionLocalProvider(
                LocalReaderPreparationDispatcher provides (held ?: LocalReaderPreparationDispatcher.current),
            ) {
                selection = rememberTextAttachmentSelectionController(candidate, ready(source))
                Column(Modifier.testTag(TEXT_ATTACHMENT_READER_BODY_TAG).verticalScroll(scroll)) {
                    TextAttachmentSelectableContent(ready(source).preview, selection, null, null, {})
                }
            }
        }
        if (held == null) {
            composeRule.waitUntil(10_000) {
                composeRule.bodyTextNodes().sumOf { it.shownText().length } > source.length * 9 / 10
            }
        }
        composeRule.waitForIdle()
    }

    /** Starts native selection on the word at the top, as a long press does. */
    private fun longPressFirstWord() {
        val top = composeRule.bodyTextNodes().first()
        composeRule.runOnIdle {
            assertTrue(selection.requestSelection(top.positionInWindow + Offset(12f, 12f)))
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertTrue(selection.selectedText("").isNotEmpty()) }
    }

    /** Copies through the native selection container and returns what reached the system clipboard. */
    @OptIn(ExperimentalTestApi::class)
    private fun nativeCopy(): String {
        composeRule.onAllNodes(isRoot()).onFirst().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
        composeRule.waitForIdle()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        return requireNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
    }

    private companion object {
        /** Mounting the selection container and seeding the pressed word take a few frames. */
        const val FRAMES_TO_SELECT = 5
    }
}
