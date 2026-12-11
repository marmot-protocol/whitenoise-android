package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedUtterance
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMappingKind
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceSpan
import dev.ipf.whitenoise.android.audio.tts.speech.SpokenOriginRun
import dev.ipf.whitenoise.android.audio.tts.speech.provenance
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan
import dev.ipf.whitenoise.android.ui.TtsActiveLeafPrefixMatcher
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsPassageHighlightIntervalsTest {
    /** Verifies diagram relation sentences highlight one contiguous per-leaf band including the arrow. */
    @Test
    fun diagramRelationSentenceBandCoversArrowBetweenConnectedNodes() {
        val diagram = "Client -> Relay -> Receiver"
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "",
                    content = diagram,
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        val firstRange = diagram.indexOf("Client") until diagram.indexOf("Relay") + "Relay".length
        val secondRange = diagram.indexOf("Relay") until diagram.length

        assertEquals(listOf(firstRange), resolver.sentenceLayoutFor(0, "b0/code", diagram)?.renderedRanges)
        assertEquals(
            listOf(firstRange),
            resolver.resolverFor(ttsPassage(projection, 0), "m1")("b0/code", diagram)?.sentenceRanges,
        )
        assertEquals(listOf(secondRange), resolver.sentenceLayoutFor(1, "b0/code", diagram)?.renderedRanges)
        assertEquals(
            listOf(secondRange),
            resolver.resolverFor(ttsPassage(projection, 1), "m1")("b0/code", diagram)?.sentenceRanges,
        )
    }

    /** Verifies two sources in one leaf separated by non-whitespace merge via the per-leaf source hull. */
    @Test
    fun sameLeafSourcesSeparatedByNonWhitespaceKeepOneContiguousBand() {
        val rendered = "alpha:beta"
        val projection =
            SpeakableTextProjection(
                text = rendered,
                spans = listOf(SpeakableTextProjectionSpan(0, rendered.length, "b0", 0, rendered.length)),
                visibleLeaves = mapOf("b0" to rendered),
            )
        val provenance = SpeechContext(Locale.US).provenance(projection.projectionId)
        val sentence =
            PreparedSentence(
                sentenceId = "s0",
                ordinal = 0,
                utterance =
                    PreparedUtterance(
                        engineText = "alpha beta",
                        originRuns =
                            listOf(
                                SpokenOriginRun(
                                    spoken = TtsTextRange(0, 5),
                                    sources = listOf(SpeechSourceSpan("b0", 0, 5)),
                                    kind = SpeechMappingKind.Identity,
                                ),
                                SpokenOriginRun(
                                    spoken = TtsTextRange(6, 10),
                                    sources = listOf(SpeechSourceSpan("b0", 6, 10)),
                                    kind = SpeechMappingKind.Identity,
                                ),
                            ),
                        provenance = provenance,
                    ),
                role = SpeechRole.Prose,
            )
        val prepared =
            PreparedSpeechMessage(
                messageIdHex = "m1",
                sentences = listOf(sentence),
                provenance = provenance,
                displayPreview = rendered,
                sourceRuns = listOf(SpeechSourceRun("b0", rendered, SpeechRole.Prose)),
            )
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        assertEquals(listOf(0 until rendered.length), resolver.sentenceLayoutFor(0, "b0", rendered)?.renderedRanges)
        assertEquals(
            listOf(0 until rendered.length),
            resolver.resolverFor(ttsPassage(projection, 0), "m1")("b0", rendered)?.sentenceRanges,
        )
    }

    /**
     * Verifies tall Markdown table body sentences exclude repeated header leaves from follow-along
     * layout coverage while keeping header and body cell visual highlights active.
     */
    @Test
    fun tallMarkdownTableExcludesHeaderLeavesFromFollowLayoutWhileKeepingHeaderHighlight() {
        val rows =
            (0 until 12).map { row ->
                listOf(
                    MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Metric $row"))),
                    MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Value $row"))),
                )
            }
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.Table(
                    alignments = emptyList(),
                    header =
                        listOf(
                            MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Name"))),
                            MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Amount"))),
                        ),
                    rows = rows,
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        // Sentence 11 corresponds to body row 11.
        assertNull(resolver.sentenceLayoutFor(11, "b0/h0", "Name"))
        assertNull(resolver.sentenceLayoutFor(11, "b0/h1", "Amount"))

        val cell0Layout = requireNotNull(resolver.sentenceLayoutFor(11, "b0/r11/c0", "Metric 11"))
        val cell1Layout = requireNotNull(resolver.sentenceLayoutFor(11, "b0/r11/c1", "Value 11"))
        assertTrue(cell0Layout.expectedCoverage.none { it.leafId.contains("/h") })
        assertEquals(cell0Layout.expectedCoverage, cell0Layout.coverage + cell1Layout.coverage)

        // Visual highlights still cover both header cells and the active body row cells.
        val highlightResolver = resolver.resolverFor(ttsPassage(projection, 11), "m1")
        assertNotNull(highlightResolver("b0/h0", "Name")?.sentenceRanges?.takeIf { it.isNotEmpty() })
        assertNotNull(highlightResolver("b0/h1", "Amount")?.sentenceRanges?.takeIf { it.isNotEmpty() })
        assertEquals(listOf(0 until "Metric 11".length), highlightResolver("b0/r11/c0", "Metric 11")?.sentenceRanges)
        assertEquals(listOf(0 until "Value 11".length), highlightResolver("b0/r11/c1", "Value 11")?.sentenceRanges)
    }

    /** Verifies disjoint visible-word spans fall back to the primary (first) span's rendered range. */
    @Test
    fun disjointReplacementWordHighlightFallsBackToPrimarySpan() {
        val code = "/* comment */"
        val projection =
            SpeakableTextProjection(
                text = code,
                spans = listOf(SpeakableTextProjectionSpan(0, code.length, "b0/code", 0, code.length)),
                visibleLeaves = mapOf("b0/code" to code),
            )
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)
        val passage =
            ttsPassage(
                projection = projection,
                sentenceIndex = 0,
                word = TtsVisibleTextSpan("b0/code", 0, 2),
            ).copy(
                visibleWord =
                    listOf(
                        TtsVisibleTextSpan("b0/code", 0, 2),
                        TtsVisibleTextSpan("b0/code", 11, 13),
                    ),
            )
        val highlight = resolver.resolverFor(passage, "m1")("b0/code", code)
        assertEquals(0 until 2, highlight?.word)
    }

    /** Verifies verbatim code leaves fall back to visible offsets for unmapped whitespace tokens when in bounds. */
    @Test
    fun verbatimCodeLeafFallsBackToVisibleRangeForUnmappedWhitespace() {
        val code = "val a = 1\n    val b = 2"
        val projection =
            SpeakableTextProjection(
                text = "val a = 1 val b = 2",
                spans =
                    listOf(
                        SpeakableTextProjectionSpan(0, 9, "b0/code", 0, 9),
                        SpeakableTextProjectionSpan(10, 19, "b0/code", 14, 23),
                    ),
                visibleLeaves = mapOf("b0/code" to code),
            )
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)
        val whitespacePassage = ttsPassage(projection, 0, TtsVisibleTextSpan("b0/code", 10, 14))
        assertEquals(10 until 14, resolver.resolverFor(whitespacePassage, "m1")("b0/code", code)?.word)

        val outOfBoundsPassage = ttsPassage(projection, 0, TtsVisibleTextSpan("b0/code", 10, 99))
        assertNull(resolver.resolverFor(outOfBoundsPassage, "m1")("b0/code", code)?.word)
    }

    /** Verifies resolver exposes active leaf prefix matching so collapsed details blocks can auto-expand. */
    @Test
    fun highlightResolverReportsActiveLeafPrefixesForDetailsExpansion() {
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.Details(
                    open = false,
                    summary = listOf(MarkdownInlineFfi.Text("More info")),
                    body = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Hidden body.")))),
                    blankLinesBefore = byteArrayOf(0),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        val summaryMatcher = resolver.resolverFor(ttsPassage(projection, 0), "m1") as TtsActiveLeafPrefixMatcher
        assertFalse(summaryMatcher.hasActiveLeafUnder(listOf("b0/d")))
        assertTrue(summaryMatcher.hasActiveLeafUnder(listOf("b0/summary")))

        val bodyMatcher = resolver.resolverFor(ttsPassage(projection, 1), "m1") as TtsActiveLeafPrefixMatcher
        assertTrue(bodyMatcher.hasActiveLeafUnder(listOf("b0/d")))
        assertFalse(bodyMatcher.hasActiveLeafUnder(listOf("b1/d")))
    }
}
