package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReaderPlainTextLayoutLifetimeTest {
    @get:Rule val composeRule = createComposeRule()

    /** A stable leaf ID still retires the old text's speech geometry and the final text on disposal. */
    @Test
    fun changingTextWithStableLeafClearsBothLayoutLifetimes() {
        val text = mutableStateOf("Original sentence.")
        val mounted = mutableStateOf(true)
        val reported = mutableSetOf<String>()
        val cleared = mutableListOf<String>()
        val reporter: TtsSentenceLayoutReporter = { _, rendered, layout, _ ->
            if (layout == null) cleared += rendered else reported += rendered
        }
        composeRule.setContent {
            WhiteNoiseTheme {
                if (mounted.value) {
                    ReaderSelectablePlainText(
                        text = text.value,
                        onSelectableTextLayoutChanged = { _, _, _ -> },
                        leafId = "plain",
                        sentenceLayoutReporter = reporter,
                    )
                }
            }
        }
        composeRule.runOnIdle {
            assertTrue("Original sentence." in reported)
            text.value = "Replacement sentence."
        }
        composeRule.runOnIdle {
            assertEquals(listOf("Original sentence."), cleared)
            assertTrue("Replacement sentence." in reported)
            mounted.value = false
        }
        composeRule.runOnIdle {
            assertEquals(listOf("Original sentence.", "Replacement sentence."), cleared)
        }
    }

    /** Replacing text while its preparation is pending shows and reports the new text, never the old result. */
    @Test
    fun replacingTextWhilePreparationIsPendingNeverReportsThePreviousText() {
        val dispatcher = QueuedDispatcher()
        val text = mutableStateOf("Original sentence.")
        val selectionTexts = mutableListOf<String>()
        val speechTexts = mutableListOf<String>()
        val selectionReporter: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit = { _, layout, _ ->
            layout?.let { selectionTexts += it.layoutInput.text.text }
        }
        val reporter: TtsSentenceLayoutReporter = { _, rendered, layout, _ ->
            if (layout != null) speechTexts += "$rendered|${layout.layoutInput.text.text}"
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalReaderPreparationDispatcher provides dispatcher) {
                WhiteNoiseTheme {
                    ReaderSelectablePlainText(
                        text = text.value,
                        onSelectableTextLayoutChanged = selectionReporter,
                        leafId = "plain",
                        sentenceLayoutReporter = reporter,
                    )
                }
            }
        }
        composeRule.runOnIdle { dispatcher.runAll() }
        composeRule.runOnIdle {
            selectionTexts.clear()
            speechTexts.clear()
            text.value = "Replacement sentence."
        }
        // The replacement's preparation is still queued; the stale first result must not be shown.
        composeRule.runOnIdle {
            assertTrue(selectionTexts.isNotEmpty())
            assertTrue(selectionTexts.all { it == "Replacement sentence." })
            assertTrue(speechTexts.all { it == "Replacement sentence.|Replacement sentence." })
            dispatcher.runAll()
        }
        composeRule.runOnIdle {
            assertTrue(selectionTexts.all { it == "Replacement sentence." })
            assertTrue(speechTexts.isNotEmpty())
            assertTrue(speechTexts.all { it == "Replacement sentence.|Replacement sentence." })
        }
    }

    /** Starting selection drops speech actions; the already prepared text must not fall back to raw shortcodes. */
    @Test
    fun droppingSentenceActionsKeepsThePreparedRenderedText() {
        val dispatcher = QueuedDispatcher()
        val speech = TtsSentenceActions(choices = { _, _ -> emptyList() }, select = { true })
        val actions = mutableStateOf<TtsSentenceActions?>(speech)
        val annotated = mutableListOf<Boolean>()
        val selectionReporter: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit = { _, layout, _ ->
            layout?.layoutInput?.text?.let { annotated += it.getStringAnnotations(0, it.length).isNotEmpty() }
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalReaderPreparationDispatcher provides dispatcher) {
                WhiteNoiseTheme {
                    ReaderSelectablePlainText(
                        text = "Hello :smile: there",
                        onSelectableTextLayoutChanged = selectionReporter,
                        leafId = "plain",
                        sentenceActions = actions.value,
                    )
                }
            }
        }
        composeRule.runOnIdle { dispatcher.runAll() }
        composeRule.runOnIdle {
            assertTrue(annotated.isNotEmpty() && annotated.last())
            annotated.clear()
            actions.value = null
        }
        composeRule.runOnIdle {
            assertTrue(annotated.all { it })
            dispatcher.runAll()
        }
    }

    /** Sentence progression preserves the independent native-selection registration. */
    @Test
    fun changingSentenceReporterDoesNotRemoveTheSelectionLayout() {
        val sentence = mutableStateOf(0)
        var removals = 0
        var reports = 0
        val reportedSentences = mutableSetOf<Int>()
        val selectionReporter: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit = { _, layout, _ ->
            if (layout == null) removals++ else reports++
        }
        composeRule.setContent {
            val target = sentence.value
            val reporter: TtsSentenceLayoutReporter =
                remember(target) { { _, _, _, _ -> reportedSentences += target } }
            WhiteNoiseTheme {
                ReaderSelectablePlainText(
                    text = "First sentence. Second sentence.",
                    onSelectableTextLayoutChanged = selectionReporter,
                    leafId = "plain",
                    sentenceLayoutReporter = reporter,
                )
            }
        }
        composeRule.runOnIdle {
            assertTrue(reports > 0)
            sentence.value = 1
        }
        composeRule.runOnIdle {
            assertEquals(setOf(0, 1), reportedSentences)
            assertEquals(0, removals)
        }
    }

    /** Markdown re-reports speech geometry without unregistering hit testing. */
    @Test
    fun markdownSentenceReporterChangesKeepSelectionHitTestingRegistered() {
        val sentence = mutableStateOf(0)
        var removals = 0
        var reports = 0
        val reportedSentences = mutableSetOf<Int>()
        val selectionReporter: (Any, TextLayoutResult?, LayoutCoordinates?) -> Unit = { _, layout, _ ->
            if (layout == null) removals++ else reports++
        }
        val document =
            MarkdownDocumentFfi(
                truncated = false,
                blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("First. Second.")))),
                blankLinesBefore = ByteArray(0),
            )
        composeRule.setContent {
            val target = sentence.value
            val reporter: TtsSentenceLayoutReporter =
                remember(target) { { _, _, _, _ -> reportedSentences += target } }
            WhiteNoiseTheme {
                MarkdownMessageBody(
                    document = document,
                    onSelectableTextLayoutChanged = selectionReporter,
                    ttsSentenceLayoutReporter = reporter,
                )
            }
        }
        composeRule.runOnIdle {
            assertTrue(reports > 0)
            sentence.value = 1
        }
        composeRule.runOnIdle {
            assertEquals(setOf(0, 1), reportedSentences)
            assertEquals(0, removals)
        }
    }
}

/** Holds dispatched work until [runAll], so "preparation pending" is deterministic. */
private class QueuedDispatcher : CoroutineDispatcher() {
    private val tasks = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        tasks.addLast(block)
    }

    fun runAll() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }
}
