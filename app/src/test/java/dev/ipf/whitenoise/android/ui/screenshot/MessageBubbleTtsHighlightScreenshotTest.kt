package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsRangeTracker
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.prepareSpeech
import dev.ipf.whitenoise.android.audio.tts.preparedQueuedMessage
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.TtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudHighlightStyle
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudProgress
import dev.ipf.whitenoise.android.ui.conversation.messages.buildTtsLeafHighlightResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.preparedHighlightSpeech
import dev.ipf.whitenoise.android.ui.conversation.messages.readAloudMessageSemantics
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberTtsReadAloudHighlightStyle
import dev.ipf.whitenoise.android.ui.conversation.messages.ttsReadAloudHighlight
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import dev.ipf.whitenoise.android.ui.mdBulletList
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdListItem
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageBubbleTtsHighlightScreenshotTest : ShotsComposeTest() {
    @Test fun expandedAmountHighlightsOriginalAtomLight() {
        renderExpandedAmount(dark = false, large = false)
        capture("message_bubble_tts_expanded_amount_light")
    }

    private fun renderExpandedAmount(
        dark: Boolean,
        large: Boolean,
    ) {
        val text = "Pay $12.50. Then pay $12.50."
        val projection = legacyTextToSpeakableProjection(text)
        val entry =
            TtsSpeakableEntry(
                "alice",
                "",
                projection.text,
                "m1",
                projectionId = projection.projectionId,
                spokenTextSpans =
                    projection.spans.map {
                        TtsSpokenTextSpan(
                            TtsTextRange(it.spokenStart, it.spokenEnd),
                            TtsVisibleTextSpan(it.leafId, it.visibleStart, it.visibleEnd),
                        )
                    },
                speechRoles = projection.speechRoles,
                visibleLeaves = projection.visibleLeaves,
            )
        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))
        val chunk = requireNotNull(preparedQueuedMessage(prepared, "alice", "", 4000)).chunks.last()
        val tracker = TtsRangeTracker().apply { record(chunk) }
        val start = chunk.text.indexOf("fifty")
        val passage = requireNotNull(tracker.passageForRange(chunk, start, start + 5))
        val resolver = buildTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = false, fontScale = if (large) 1.3f else 1f) {
                BubbleFixture(mine = false, tag = TAG) { style ->
                    HighlightedPlainLeaf(text = text, resolver = resolver, style = style)
                }
            }
        }
    }

    @Test fun plainIncomingWordHighlightLight() {
        capturePlain("message_bubble_tts_plain_incoming_word_light", "Hello bright world.", 6, 12, mine = false)
    }

    @Test fun plainOutgoingWordHighlightDark() =
        capturePlain(
            "message_bubble_tts_plain_outgoing_word_dark",
            "Hello bright world.",
            6,
            12,
            mine = true,
            look = ShotsLook(darkTheme = true),
        )

    /**
     * Records the visual contract that an active progress announcement shares
     * the rendered message node and does not add height to its bubble.
     */
    @Test fun activeProgressKeepsNaturalBubbleHeightLight() {
        val text = "A naturally sized message bubble."
        val resolver = plainResolver(text, 2, 11)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                BubbleFixture(mine = false, tag = TAG) { style ->
                    readAloudMessageSemantics(
                        progress = TtsReadAloudProgress(0, 1, 0, 1),
                    ) {
                        HighlightedPlainLeaf(text = text, resolver = resolver, style = style)
                    }
                }
            }
        }
        capture("message_bubble_tts_natural_height_light")
    }

    @Test fun rangeSilentEstimatedWordHighlightLight() {
        val text = "Estimated timing follows speech."
        val wordStart = text.indexOf("timing")
        capturePlain(
            "message_bubble_tts_range_silent_estimated_word_light",
            text,
            wordStart,
            wordStart + "timing".length,
            mine = false,
        )
    }

    // The URL is rendered but never spoken, so the sentence band covers the
    // two rendered pieces around it and leaves the link itself unpainted.
    @Test fun plainIncomingOmittedUrlSentenceBandLight() {
        captureOmittedUrl("message_bubble_tts_omitted_url_incoming_light", mine = false, look = ShotsLook())
    }

    @Test fun plainOutgoingOmittedUrlSentenceBandAmoled() =
        captureOmittedUrl(
            "message_bubble_tts_omitted_url_outgoing_amoled",
            mine = true,
            look = ShotsLook(darkTheme = true, amoled = true),
        )

    @Test fun markdownIncomingSentenceFallbackAmoled() =
        captureMarkdownHighlight(
            "message_bubble_tts_markdown_incoming_sentence_amoled",
            READ_ALOUD_DOC,
            mine = false,
            look = ShotsLook(darkTheme = true, amoled = true),
        )

    @Test fun markdownOutgoingWordHighlightLargeFont() =
        captureMarkdownHighlight(
            "message_bubble_tts_markdown_outgoing_word_large_font",
            READ_ALOUD_DOC,
            mine = true,
            look = ShotsLook(fontScale = 1.3f),
            word = TtsVisibleTextSpan("b0/n1/n0", 0, 5),
        )

    @Test fun editedMarkdownIncomingWordHighlightLight() =
        captureMarkdownHighlight(
            "message_bubble_tts_edited_markdown_incoming_word_light",
            mdParagraphDoc(mdText("Edited "), mdEmph("value")),
            mine = false,
            word = TtsVisibleTextSpan("b0/n1/n0", 0, 5),
        )

    @Test fun nestedListIncomingWordHighlightLight() {
        val nested = mdBulletList(mdListItem(mdParagraph(mdText("Nested "), mdStrong("word"), mdText(" active"))))
        val document =
            mdDoc(mdBulletList(mdListItem(mdParagraph("Outer row"), nested), mdListItem(mdParagraph("Sibling row"))))
        captureMarkdownHighlight(
            "message_bubble_tts_nested_list_incoming_word_light",
            document,
            mine = false,
            sentenceIndex = 1,
            word = TtsVisibleTextSpan("b0/i0/b1/i0/b0/n1/n0", 0, 4),
        )
    }

    private fun capture(name: String) = composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")

    private fun plainResolver(
        text: String,
        wordStart: Int,
        wordEnd: Int,
    ): TtsLeafHighlightResolver? {
        val projection = legacyTextToSpeakableProjection(text)
        val passage =
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = projection.projectionId,
                visibleWord = listOf(TtsVisibleTextSpan("plain", wordStart, wordEnd)),
            )
        return buildTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))
    }

    private fun capturePlain(
        name: String,
        text: String,
        wordStart: Int,
        wordEnd: Int,
        mine: Boolean,
        look: ShotsLook = ShotsLook(),
    ) {
        val resolver = plainResolver(text, wordStart, wordEnd)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = look.darkTheme, amoled = look.amoled, fontScale = look.fontScale) {
                BubbleFixture(mine = mine, tag = TAG) { style ->
                    HighlightedPlainLeaf(text = text, resolver = resolver, style = style)
                }
            }
        }
        capture(name)
    }

    private fun captureOmittedUrl(
        name: String,
        mine: Boolean,
        look: ShotsLook,
    ) {
        val text = "Check https://example.com/page now."
        val wordStart = text.indexOf("now")
        capturePlain(name, text, wordStart, wordStart + 3, mine = mine, look = look)
    }

    private fun captureMarkdownHighlight(
        name: String,
        document: MarkdownDocumentFfi,
        mine: Boolean,
        look: ShotsLook = ShotsLook(),
        sentenceIndex: Int = 0,
        word: TtsVisibleTextSpan? = null,
    ) {
        val projection = markdownDocumentToSpeakableProjection(document)
        val passage =
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = sentenceIndex,
                projectionId = projection.projectionId,
                visibleWord = listOfNotNull(word),
            )
        val resolver = buildTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = look.darkTheme, amoled = look.amoled, fontScale = look.fontScale) {
                BubbleFixture(mine = mine, tag = TAG) { style ->
                    MarkdownMessageBody(
                        document,
                        ttsLeafHighlightResolver = resolver,
                        ttsReadAloudHighlightStyle = style,
                    )
                }
            }
        }
        capture(name)
    }

    private companion object {
        const val TAG = "message-bubble-tts-highlight"
        val READ_ALOUD_DOC = mdParagraphDoc(mdText("Read "), mdStrong("aloud"), mdText(" now."))
    }
}

@Composable
private fun BubbleFixture(
    mine: Boolean,
    tag: String,
    content: @Composable (TtsReadAloudHighlightStyle) -> Unit,
) {
    val bubbleColor =
        if (mine) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    val pageColor =
        if (MaterialTheme.colorScheme.background == Color.Black) {
            Color.Black
        } else {
            MaterialTheme.colorScheme.background
        }
    val bubbleContent =
        if (mine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val highlightStyle =
        rememberTtsReadAloudHighlightStyle(
            background = bubbleColor,
            content = bubbleContent,
            sentenceAccent = MaterialTheme.colorScheme.outlineVariant,
            wordAccent = MaterialTheme.colorScheme.tertiary,
            amoled = isAmoledSurfaceTheme(),
        )
    Surface(color = pageColor) {
        Column(
            modifier = Modifier.width(360.dp).padding(16.dp).testTag(tag),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
            ) {
                Surface(
                    color = bubbleColor,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.width(260.dp),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        content(highlightStyle)
                    }
                }
            }
        }
    }
}

@Composable
private fun HighlightedPlainLeaf(
    text: String,
    resolver: TtsLeafHighlightResolver?,
    style: TtsReadAloudHighlightStyle,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val highlight = resolver?.invoke("plain", text)
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.ttsReadAloudHighlight(layout, highlight, style),
        onTextLayout = { layout = it },
    )
}
