package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.TtsLeafHighlight
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageBubbleTtsHighlightTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test
    fun plainTextLeafDrawsHighlightForActiveWord() {
        val projection = legacyTextToSpeakableProjection("Hello bright world.")
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 6, 12))
        val resolver = resolverFor(passage, projection) as TtsLeafHighlightResolver
        var captured: TtsLeafHighlight? = null
        composeRule.setThemed {
            val highlight = resolver("plain", "Hello bright world.")
            captured = highlight
            HighlightedPlainText(text = "Hello bright world.", highlightRange = highlight)
        }
        composeRule.waitForIdle()
        assertEquals(0 until 19, captured?.sentence)
        assertEquals(6 until 12, captured?.word)
    }

    @Test
    fun omittedUrlBubbleDrawsSentenceBandAndWordAccent() {
        val rendered = "Check https://example.com/page now."
        val wordStart = rendered.indexOf("now")
        val projection = legacyTextToSpeakableProjection(rendered)
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", wordStart, wordStart + 3))
        val resolver = resolverFor(passage, projection) as TtsLeafHighlightResolver
        var captured: TtsLeafHighlight? = null
        composeRule.setThemed {
            val highlight = resolver("plain", rendered)
            captured = highlight
            HighlightedPlainText(text = rendered, highlightRange = highlight, testTag = "url-highlighted-text")
        }
        composeRule.waitForIdle()
        assertEquals(2, captured?.sentenceRanges?.size)
        assertEquals(wordStart until wordStart + 3, captured?.word)
        val semantics = composeRule.onNodeWithTag("url-highlighted-text").fetchSemanticsNode().config
        assertEquals(wordStart until wordStart + 3, semantics.getOrNull(TtsReadAloudHighlightRangeKey))
        assertEquals(0 until rendered.length, semantics.getOrNull(TtsReadAloudSentenceHighlightRangeKey))
    }

    @Test
    fun visibleWordUpdatesRecomposeHighlightWithoutRelayout() {
        val projection = legacyTextToSpeakableProjection("Hello bright world.")
        var passage by mutableStateOf(ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 6, 12)))
        composeRule.setThemed {
            val resolver =
                rememberTtsLeafHighlightResolver(
                    passage = passage,
                    messageIdHex = "m1",
                    projection = projection,
                    prepared = preparedHighlightSpeech(projection),
                ) as TtsLeafHighlightResolver
            HighlightedPlainText(
                text = "Hello bright world.",
                highlightRange = resolver("plain", "Hello bright world."),
                testTag = "highlighted-text",
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hello bright world.").assertExists()
        passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 13, 18))
        composeRule.waitForIdle()
        val semantics = composeRule.onNodeWithTag("highlighted-text").fetchSemanticsNode().config
        assertEquals(13 until 18, semantics.getOrNull(TtsReadAloudHighlightRangeKey))
    }

    /** Text selection and a collapsed body each suppress an otherwise matching resolver. */
    @Test
    fun selectionModeAndCollapsedLongMessageSuppressHighlightResolver() {
        val projection = legacyTextToSpeakableProjection("Hello world.")
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 0, 5))
        val resolver = resolverFor(passage, projection)
        for ((selecting, collapsed) in listOf(true to false, false to true)) {
            val active =
                activeTtsLeafHighlightResolver(
                    resolver = resolver,
                    textSelectionMode = selecting,
                    suppressForCollapsed = collapsed,
                )
            assertNull("selecting=$selecting collapsed=$collapsed", active?.invoke("plain", "Hello world."))
        }
    }

    /** Collapse suppression waits for a measurement and then applies only past the height limit. */
    @Test
    fun collapseEnabledBodyIsCollapsedUntilMeasuredAndBeyondTheLimit() {
        listOf(null to true, 40 to false, 401 to true).forEach { (height, collapsed) ->
            assertEquals(
                "height=$height",
                collapsed,
                ttsBodyIsCollapsed(collapseEnabled = true, measuredBodyHeightPx = height, maxBodyHeightPx = 400),
            )
        }
    }

    @Test
    fun readAloudProgressPreservesMessageTextAndAnnouncesSentenceChanges() {
        val progress = TtsReadAloudProgress(sentenceIndex = 1, sentenceCount = 3, messageIndex = 0, messageCount = 2)
        composeRule.setThemed {
            readAloudMessageSemantics(progress = progress) {
                Text(text = "Hello bright world.")
            }
        }
        composeRule.onNodeWithText("Hello bright world.").assertExists()
        composeRule
            .onNodeWithTag("tts-read-aloud-progress")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf(app.getString(R.string.tts_bar_progress, 2, 3, 1, 2)),
                ),
            )
    }

    @Test
    fun staleMessageIdDoesNotResolveHighlight() {
        val projection = legacyTextToSpeakableProjection("Hello world.")
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 0, 5), messageIdHex = "other")
        val resolver = resolverFor(passage, projection)
        assertNull(resolver?.invoke("plain", "Hello world."))
    }

    @Test
    fun rangeAtLineStartUsesOnlyTheOwningLineCharacterCells() {
        val text = "Previous line.\nSecond sentence."
        val layout = measure(text)
        val start = text.indexOf("Second")
        val startCell = layout.getBoundingBox(start)
        val boxes = highlightBoundingBoxes(layout, TextRange(start, text.length))
        assertTrue(boxes.isNotEmpty())
        assertEquals(startCell.left, boxes.first().bounds.left, FLOAT_TOLERANCE)
        assertEquals(startCell.top, boxes.first().bounds.top, FLOAT_TOLERANCE)
        assertTrue(boxes.none { it.bounds.top < startCell.top })
    }

    private fun resolverFor(
        passage: TtsPassage,
        projection: SpeakableTextProjection,
    ) = buildTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))

    private fun measure(text: String): TextLayoutResult {
        lateinit var result: TextLayoutResult
        composeRule.setContent {
            Text(
                text = text,
                modifier = Modifier.width(220.dp),
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 16.sp),
                onTextLayout = { result = it },
            )
        }
        composeRule.waitForIdle()
        return result
    }

    private companion object {
        const val FLOAT_TOLERANCE = 0.01f
    }
}

@Composable
private fun HighlightedPlainText(
    text: String,
    highlightRange: TtsLeafHighlight?,
    testTag: String? = null,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val style =
        rememberTtsReadAloudHighlightStyle(
            background = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            sentenceAccent = MaterialTheme.colorScheme.outlineVariant,
            wordAccent = MaterialTheme.colorScheme.tertiary,
            amoled = false,
        )
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Text(
            text = text,
            modifier =
                Modifier
                    .width(280.dp)
                    .padding(12.dp)
                    .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
                    .ttsReadAloudHighlight(layout, highlightRange, style),
            onTextLayout = { layout = it },
        )
    }
}
