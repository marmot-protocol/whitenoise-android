package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.ui.MARKDOWN_SPEAKABLE_MAX_LENGTH
import dev.ipf.whitenoise.android.ui.TtsSentenceChoice
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.renderedHighlight
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TtsPassageHighlightMappingTest {
    /** A leaf offers its own sentences in reading order, a parent its children's, and a list marker none. */
    @Test
    fun eachRenderedLeafOffersOnlyItsOwnSentences() {
        val document =
            markdownDocumentOf(
                paragraph("One. Two."),
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet("-"),
                    tight = true,
                    items =
                        listOf(
                            listItem(
                                MarkdownInlineFfi.Text("Read "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("aloud"))),
                                MarkdownInlineFfi.Text(" now."),
                            ),
                            listItem(MarkdownInlineFfi.Text("Last row.")),
                        ),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))

        assertEquals(listOf(0, 1), resolver.sentenceChoices("b0", "One. Two.").map { it.ordinal })
        assertEquals(listOf("One.", "Two."), resolver.sentenceChoices("b0", "One. Two.").map { it.excerpt.trim() })
        assertEquals(listOf(2), resolver.sentenceChoices("b1/i0/b0", "Read aloud now.").map { it.ordinal })
        assertEquals(listOf(3), resolver.sentenceChoices("b1/i1/b0", "Last row.").map { it.ordinal })
        assertEquals(listOf(2, 3), resolver.sentencesByRenderedLeaf["b1"]?.map { it.ordinal })
        assertEquals(emptyList<TtsSentenceChoice>(), resolver.sentenceChoices("b1/m0", "•"))
    }

    /** Leaves look only at their own spans. The whole document is read once for a sentence, however many leaves ask. */
    @Test
    fun leavesShareOneDocumentScanPerSentence() {
        val texts = List(20) { "Paragraph number $it." }
        val document = markdownDocumentOf(*texts.map { paragraph(it) }.toTypedArray())
        val original = markdownDocumentToSpeakableProjection(document)
        val spans = CountingList(original.spans)
        val resolver = TtsHighlightProjectionResolver(original.copy(spans = spans), preparedHighlightSpeech(original))
        spans.scans = 0

        texts.forEachIndexed { index, text ->
            assertEquals(listOf(index), resolver.sentenceChoices("b$index", text).map { it.ordinal })
        }
        assertEquals("choices never read the whole document", 0, spans.scans)

        val covered = texts.indices.filter { resolver.sentenceLayoutFor(3, "b$it", texts[it]) != null }
        assertEquals(listOf(3), covered)
        assertEquals("one sentence reads the document once", 1, spans.scans)
    }

    /** Counts how often the whole list is read. */
    private class CountingList<T>(
        private val items: List<T>,
    ) : List<T> by items {
        var scans = 0

        /** Starts one more pass over the list. */
        override fun iterator(): Iterator<T> = items.iterator().also { scans++ }
    }

    @Test
    fun activeMixedMarkdownListRowHighlightsItsWordAndNoMarker() {
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet("-"),
                    tight = true,
                    items =
                        listOf(
                            listItem(MarkdownInlineFfi.Text("First row")),
                            listItem(
                                MarkdownInlineFfi.Text("Read "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("aloud"))),
                                MarkdownInlineFfi.Text(" now"),
                            ),
                        ),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val passage = ttsPassage(projection, 1, TtsVisibleTextSpan("b0/i1/b0/n1/n0", 0, 5))
        val resolver = createTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))

        // A marker is never spoken, so it never carries the cue for what is
        // being read, neither its own row's nor a sibling's.
        assertNull(resolver("b0/m0", "•"))
        assertNull(resolver("b0/m1", "•"))
        assertEquals(5 until 10, resolver("b0/i1/b0", "Read aloud now")?.word)
    }

    @Test
    fun nestedListSentenceHighlightsItsTextAndNoMarker() {
        val nestedList =
            MarkdownBlockFfi.ListBlock(
                kind = MarkdownListKindFfi.Bullet("-"),
                tight = true,
                items = listOf(listItem(MarkdownInlineFfi.Text("Nested row"))),
            )
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet("-"),
                    tight = true,
                    items =
                        listOf(
                            MarkdownListItemFfi(
                                blocks =
                                    listOf(
                                        MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Outer row"))),
                                        nestedList,
                                    ),
                                checked = null,
                                blankLinesBefore = byteArrayOf(),
                            ),
                        ),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val passage = ttsPassage(projection, 1)
        val resolver = createTtsLeafHighlightResolver(passage, "m1", projection, preparedHighlightSpeech(projection))
        assertNull(resolver("b0/m0", "•"))
        assertNull(resolver("b0/i0/b1/m0", "•"))
        assertEquals(listOf(0 until 10), resolver("b0/i0/b1/i0/b0", "Nested row")?.sentenceRanges)
    }

    @Test
    fun multiBlockDetailsContentResolvesAgainstSiblingBlockLeafId() {
        val document =
            markdownDocumentOf(
                paragraph("<details>", "<summary>Logs</summary>"),
                paragraph("hidden line"),
                paragraph("</details>"),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("b1/n0", 0, 6))
        assertEquals(0 until 6, passage.renderedHighlight(projection, "b1", "hidden line"))
        assertNull(passage.renderedHighlight(projection, "b0/b0", "hidden line"))
    }

    /** Each queued sentence of a two-paragraph message highlights only its own rendered leaf. */
    @Test
    fun queuedSentenceHighlightsOnlyItsRenderedLeaf() {
        val projection = alphaBetaProjection()
        val leaves = listOf("b0" to "Alpha ", "b1" to "Beta.")
        leaves.forEachIndexed { sentenceIndex, (leaf, text) ->
            val passage = ttsPassage(projection, sentenceIndex)
            val (otherLeaf, otherText) = leaves[1 - sentenceIndex]
            assertEquals("sentence=$sentenceIndex", 0 until 5, passage.renderedHighlight(projection, leaf, text))
            assertNull("sentence=$sentenceIndex", passage.renderedHighlight(projection, otherLeaf, otherText))
        }
    }

    private fun alphaBetaProjection() =
        markdownDocumentToSpeakableProjection(
            markdownDocumentOf(
                MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text("Alpha "))),
                MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text("Beta."))),
            ),
        )

    @Test
    fun tableSentenceHighlightsOnlyTheActiveCellLeaf() {
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.Table(
                    alignments = emptyList(),
                    header =
                        listOf(
                            MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("One"))),
                            MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Two"))),
                        ),
                    rows = emptyList(),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val passage = ttsPassage(projection, 1)
        assertEquals(0 until 3, passage.renderedHighlight(projection, "b0/h1", "Two"))
        assertNull(passage.renderedHighlight(projection, "b0/h0", "One"))
    }

    @Test
    fun omittedUrlKeepsSentenceBandOnBothRenderedSides() {
        val rendered = "Check https://example.com/page now."
        val projection = legacyTextToSpeakableProjection(rendered)
        val passage = ttsPassage(projection)
        val highlight =
            createTtsLeafHighlightResolver(
                passage = passage,
                messageIdHex = "m1",
                projection = projection,
                prepared = preparedHighlightSpeech(projection),
            )("plain", rendered)

        // The URL is rendered but never spoken, so the spoken sentence covers
        // two disjoint rendered pieces. Both keep the band; the URL does not.
        assertEquals(
            listOf(0 until rendered.indexOf("https"), rendered.indexOf("now.") until rendered.length),
            highlight?.sentenceRanges,
        )
        assertEquals(0 until rendered.length, highlight?.sentence)
    }

    @Test
    fun repeatedWordUsesVisibleCoordinates() {
        val projection = legacyTextToSpeakableProjection("cat cat cat")
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 4, 7))
        assertEquals(4 until 7, passage.renderedHighlight(projection, "plain", "cat cat cat"))
    }

    @Test
    fun repeatedSentenceUsesSentenceProjectionCoordinates() {
        val projection = legacyTextToSpeakableProjection("Done. Done.")
        val passage = ttsPassage(projection, 1)
        assertEquals(6 until 11, passage.renderedHighlight(projection, "plain", "Done. Done."))
    }

    @Test
    fun multilineCodeBlockSupportsHighlightFollowLayoutAndSeek() {
        val source = "fun greet(name: String) {\n    val out = name.trim()\n    return out\n}"
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "kotlin",
                    content = "$source\n",
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        assertEquals(source, projection.speechRoles["b0/code"]?.text)
        assertEquals(source, projection.visibleLeaves["b0/code"])
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        val line1Layout = resolver.sentenceLayoutFor(1, "b0/code", source)
        assertEquals(
            listOf(source.indexOf("val") until source.indexOf("trim()") + 6),
            line1Layout?.renderedRanges,
        )

        val line2Passage = ttsPassage(projection, 2)
        val line2Highlight = resolver.resolverFor(line2Passage, "m1")("b0/code", source)
        val returnStart = source.indexOf("return")
        assertEquals(
            listOf(returnStart until source.indexOf("out", returnStart) + 3),
            line2Highlight?.sentenceRanges,
        )

        assertEquals(
            2,
            resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("b0/code", source, returnStart)),
        )
    }

    @Test
    fun codeBlockWithStrippedUnsafeCharsKeepsSpeechRolesAndVisibleLeavesAligned() {
        val raw = "\uFEFFval x = 1\n\u200Bval y = 2\n"
        val rendered = "val x = 1\nval y = 2"
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "kotlin",
                    content = raw,
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        assertEquals(rendered, projection.visibleLeaves["b0/code"])
        assertEquals(rendered, projection.speechRoles["b0/code"]?.text)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)
        val line1Start = rendered.indexOf("val y")
        assertEquals(
            1,
            resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("b0/code", rendered, line1Start)),
        )
    }

    /** Verifies supplementary chars near the speech cap stay UTF-16 bounded and clipping never invents a diagram. */
    @Test
    fun clippedCodeBlockKeepsUtf16BudgetAlignmentAndDoesNotFlipIntoDiagram() {
        val diagramClipFiller = "a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH - 8)
        val nonDiagramDoc =
            markdownDocumentOf(
                MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(diagramClipFiller))),
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "",
                    content = "A -> B\nnot_a_diagram()",
                ),
            )
        val nonDiagramProjection = markdownDocumentToSpeakableProjection(nonDiagramDoc)
        assertEquals(SpeechRole.CodeBlock, nonDiagramProjection.speechRoles["b1/code"]?.role)

        val emojiFiller = "a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH - 22)
        val emojiDoc =
            markdownDocumentOf(
                MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(emojiFiller))),
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "kotlin",
                    content = "\uD83D\uDE00".repeat(30),
                ),
            )
        val emojiProjection = markdownDocumentToSpeakableProjection(emojiDoc)
        val role = requireNotNull(emojiProjection.speechRoles["b1/code"])
        val maxProjectedVisibleEnd =
            emojiProjection.spans
                .filter { it.leafId == "b1/code" }
                .maxOf { it.visibleEnd }
        assertEquals(maxProjectedVisibleEnd, role.text.length)
    }

    private fun paragraph(vararg lines: String): MarkdownBlockFfi.Paragraph {
        val inlines = mutableListOf<MarkdownInlineFfi>()
        lines.forEachIndexed { index, line ->
            if (index > 0) inlines += MarkdownInlineFfi.SoftBreak
            inlines += MarkdownInlineFfi.Text(line)
        }
        return MarkdownBlockFfi.Paragraph(inlines)
    }

    private fun listItem(vararg inlines: MarkdownInlineFfi) =
        MarkdownListItemFfi(
            blocks = listOf(MarkdownBlockFfi.Paragraph(inlines.toList())),
            checked = null,
            blankLinesBefore = byteArrayOf(),
        )
}
