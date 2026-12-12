package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.prepareSpeech
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Regression tests for inline code inside prose/tables, adjacent/header-only tables, framing, and LiteralCode. */
class InlineCodeAndTablePreparationTest {
    /** Verifies prose interspersed with inline code stays one sentence with exact provenance and no stray commas. */
    @Test
    fun inlineCodeStaysInsideProseSentenceWithExactProvenance() {
        val text = "Set host, port, and timeout in config.toml."
        val entry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = text,
                messageIdHex = "m1",
                projectionId = "p1",
                spokenTextSpans =
                    listOf(
                        span(0, 4, "b0/n0", 0, 4),
                        span(4, 8, "b0/n1", 0, 4),
                        span(8, 10, "b0/n2", 0, 2),
                        span(10, 14, "b0/n3", 0, 4),
                        span(14, 20, "b0/n4", 0, 6),
                        span(20, 27, "b0/n5", 0, 7),
                        span(27, 31, "b0/n6", 0, 4),
                        span(31, 42, "b0/n7", 0, 11),
                        span(42, 43, "b0/n8", 0, 1),
                    ),
                speechRoles =
                    mapOf(
                        "b0/n1" to SpeechSourceRun("b0/n1", "host", SpeechRole.InlineCode),
                        "b0/n3" to SpeechSourceRun("b0/n3", "port", SpeechRole.InlineCode),
                        "b0/n5" to SpeechSourceRun("b0/n5", "timeout", SpeechRole.InlineCode),
                        "b0/n7" to SpeechSourceRun("b0/n7", "config.toml", SpeechRole.InlineCode),
                    ),
            )

        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))

        assertEquals(1, prepared.sentences.size)
        val utterance = prepared.sentences.single().utterance
        assertEquals("Set host, port, and timeout in config dot toml.", utterance.engineText)
        assertFalse(utterance.engineText.contains("Indent"))
        assertTrue(utterance.originRuns.none { it.kind != SpeechMappingKind.Synthetic && it.sources.isEmpty() })
        assertEquals(listOf(SpeechSourceSpan("b0/n7", 0, 6)), utterance.spansFor("config"))
        assertEquals(listOf(SpeechSourceSpan("b0/n1", 0, 4)), utterance.spansFor("host"))
    }

    /** Verifies a paragraph beginning with inline code does not shatter a following paragraph's inline code. */
    @Test
    fun inlineCodeAtParagraphStartKeepsFollowingParagraphIntact() {
        val twoParaText = "npm is a tool. Run npm install now."
        val twoParaEntry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = twoParaText,
                messageIdHex = "m1",
                projectionId = "p1b",
                spokenTextSpans =
                    listOf(
                        span(0, 3, "b0/n0", 0, 3),
                        span(3, 14, "b0/n1", 0, 11),
                        span(15, 19, "b1/n0", 0, 4),
                        span(19, 30, "b1/n1", 0, 11),
                        span(30, 35, "b1/n2", 0, 5),
                    ),
                speechRoles =
                    mapOf(
                        "b0/n0" to SpeechSourceRun("b0/n0", "npm", SpeechRole.InlineCode),
                        "b1/n1" to SpeechSourceRun("b1/n1", "npm install", SpeechRole.InlineCode),
                    ),
            )
        val twoParaPrepared = requireNotNull(twoParaEntry.prepareSpeech(SpeechContext(Locale.US)))
        assertEquals(2, twoParaPrepared.sentences.size)
        assertEquals("npm is a tool.", twoParaPrepared.sentences[0].utterance.engineText)
        assertEquals("Run npm install now.", twoParaPrepared.sentences[1].utterance.engineText)
    }

    /** Verifies inline code inside table cells stays inside the table and preserves both cell and code provenance. */
    @Test
    fun inlineCodeInsideTableCellPreservesTableStructureAndProvenance() {
        val text = "Key. Value. max_retries. Set retries_cap to 3."
        val entry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = text,
                messageIdHex = "m1",
                projectionId = "p2",
                spokenTextSpans =
                    listOf(
                        span(0, 3, "b0/h0/n0", 0, 3),
                        span(5, 10, "b0/h1/n0", 0, 5),
                        span(12, 23, "b0/r0/c0/n0", 0, 11),
                        span(25, 29, "b0/r0/c1/n0", 0, 4),
                        span(29, 40, "b0/r0/c1/n1", 0, 11),
                        span(40, 45, "b0/r0/c1/n2", 0, 5),
                    ),
                speechRoles =
                    mapOf(
                        "b0/r0/c0/n0" to SpeechSourceRun("b0/r0/c0/n0", "max_retries", SpeechRole.InlineCode),
                        "b0/r0/c1/n1" to SpeechSourceRun("b0/r0/c1/n1", "retries_cap", SpeechRole.InlineCode),
                    ),
            )

        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))

        assertEquals(1, prepared.sentences.size)
        val utterance = prepared.sentences.single().utterance
        assertTrue(utterance.engineText.contains("Key: max retries."))
        assertTrue(utterance.engineText.contains("Value: Set retries cap to three."))
        assertTrue(utterance.originRuns.none { it.kind != SpeechMappingKind.Synthetic && it.sources.isEmpty() })
        assertTrue(utterance.originRuns.flatMap { it.sources }.any { it.leafId == "b0/r0/c0/n0" })
        assertTrue(utterance.originRuns.flatMap { it.sources }.any { it.leafId == "b0/r0/c1/n1" })
    }

    /** Verifies adjacent tables with distinct tableIds never merge and header-only tables are still spoken. */
    @Test
    fun adjacentTablesStaySeparateAndHeaderOnlyTablesAreSpoken() {
        val adjacent =
            prepareMessage(
                SpeechSourceRun("b0/h0", "A", SpeechRole.Prose, structure = SpeechStructure.TableHeader(0, "b0")),
                SpeechSourceRun("b0/r0/c0", "1", SpeechRole.Prose, structure = SpeechStructure.TableCell(0, 0, "b0")),
                SpeechSourceRun("b1/h0", "B", SpeechRole.Prose, structure = SpeechStructure.TableHeader(0, "b1")),
                SpeechSourceRun("b1/r0/c0", "2", SpeechRole.Prose, structure = SpeechStructure.TableCell(0, 0, "b1")),
            )

        assertEquals(2, adjacent.sentences.size)
        assertTrue(
            adjacent.sentences[0]
                .utterance.engineText
                .contains("A: one."),
        )
        assertFalse(
            adjacent.sentences[0]
                .utterance.engineText
                .contains("B:"),
        )
        assertTrue(
            adjacent.sentences[1]
                .utterance.engineText
                .contains("B: two."),
        )

        val headerOnly =
            prepareMessage(
                SpeechSourceRun("b0/h0", "One", SpeechRole.Prose, structure = SpeechStructure.TableHeader(0, "b0")),
                SpeechSourceRun("b0/h1", "Two", SpeechRole.Prose, structure = SpeechStructure.TableHeader(1, "b0")),
            )

        assertEquals(1, headerOnly.sentences.size)
        assertTrue(
            headerOnly.sentences
                .single()
                .utterance.engineText
                .contains("One. Two."),
        )
    }

    /** Verifies code-block framing, brace indent suppression, and multi-line block comments in preparation. */
    @Test
    fun codeBlockFramingBraceIndentSuppressionAndMultilineCommentAcrossSentences() {
        val kotlinBlock = "/**\n * Greets user.\n */\nfun hi() {\n    run()\n}"
        val prepared =
            prepareMessage(sourceRun(kotlinBlock, SpeechRole.CodeBlock, leafId = "b0/code", languageTag = "kotlin"))
        val spoken = prepared.sentences.joinToString(" ") { it.utterance.engineText }

        assertTrue(
            prepared.sentences
                .first()
                .utterance.engineText
                .startsWith("Kotlin code. "),
        )
        assertTrue(spoken.contains("Greets user."))
        assertFalse(spoken.contains("slash power", ignoreCase = true))
        assertFalse("brace-delimited Kotlin block should suppress Indent", spoken.contains("Indent"))
        assertFalse("brace-delimited Kotlin block should suppress Dedent", spoken.contains("Dedent"))

        val pythonBlock = "if ready:\n    run()\nstop()"
        val pythonPrepared =
            prepareMessage(sourceRun(pythonBlock, SpeechRole.CodeBlock, leafId = "b0/code", languageTag = "python"))
        val pythonSpoken = pythonPrepared.sentences.joinToString(" ") { it.utterance.engineText }
        assertTrue(
            pythonPrepared.sentences
                .first()
                .utterance.engineText
                .startsWith("Python code. "),
        )
        assertTrue(pythonSpoken.contains("Indent."))
        assertTrue(pythonSpoken.contains("Dedent."))

        val braceFreeDoc = "/**\n * Computes sum.\n */\nval x = 1"
        val braceFreePrepared =
            prepareMessage(sourceRun(braceFreeDoc, SpeechRole.CodeBlock, leafId = "b0/code", languageTag = "kotlin"))
        val braceFreeSpoken = braceFreePrepared.sentences.joinToString(" ") { it.utterance.engineText }
        assertTrue(braceFreeSpoken.contains("Computes sum."))
        assertFalse("comment asterisk margin must not trigger Indent", braceFreeSpoken.contains("Indent"))
        assertFalse("comment asterisk margin must not trigger Dedent", braceFreeSpoken.contains("Dedent"))
    }

    /** Verifies LiteralCode segments line by line with LF/CRLF blank lines and never double-announces Indent. */
    @Test
    fun literalCodeSegmentsLinesAndBlankLinesWithoutIndentAnnouncement() {
        val source = "  x \n\n\ty"
        val prepared =
            prepareMessage(
                sourceRun(source, SpeechRole.CodeBlock, leafId = "b0/code", languageTag = "kotlin"),
                context = SpeechContext(Locale.US, mode = SpeechMode.LiteralCode),
            )

        assertEquals(3, prepared.sentences.size)
        assertEquals("space space x space", prepared.sentences[0].utterance.engineText)
        assertEquals("New line.", prepared.sentences[1].utterance.engineText)
        assertEquals("New line. tab y", prepared.sentences[2].utterance.engineText)
        assertTrue(prepared.sentences.none { it.utterance.engineText.contains("Indent") })
        assertTrue(
            prepared.sentences.flatMap { it.utterance.originRuns }.none {
                it.kind != SpeechMappingKind.Synthetic && it.sources.isEmpty()
            },
        )

        val crlfPrepared =
            prepareMessage(
                sourceRun("  x \r\n\r\n\ty", SpeechRole.CodeBlock, leafId = "b0/code", languageTag = "kotlin"),
                context = SpeechContext(Locale.US, mode = SpeechMode.LiteralCode),
            )
        assertEquals("New line.", crlfPrepared.sentences[1].utterance.engineText)

        val paddedInline =
            prepareMessage(
                sourceRun(" x ", SpeechRole.InlineCode, leafId = "b0/n0"),
                context = SpeechContext(Locale.US, mode = SpeechMode.LiteralCode),
            )
        assertEquals(
            "space x space",
            paddedInline.sentences
                .single()
                .utterance.engineText,
        )
    }

    /** Verifies adjacent inline-code spans separated only by a space stay distinct words when spoken. */
    @Test
    fun adjacentInlineCodeSpansKeepInterveningWhitespaceSeparator() {
        val compareEntry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = "Compare foo bar.",
                messageIdHex = "m1",
                projectionId = "p-adj-1",
                spokenTextSpans =
                    listOf(
                        span(0, 8, "b0/n0", 0, 8),
                        span(8, 11, "b0/n1", 0, 3),
                        span(11, 12, "b0/n2", 0, 1),
                        span(12, 15, "b0/n3", 0, 3),
                        span(15, 16, "b0/n4", 0, 1),
                    ),
                speechRoles =
                    mapOf(
                        "b0/n1" to SpeechSourceRun("b0/n1", "foo", SpeechRole.InlineCode),
                        "b0/n3" to SpeechSourceRun("b0/n3", "bar", SpeechRole.InlineCode),
                    ),
            )
        val compareUtterance =
            requireNotNull(compareEntry.prepareSpeech(SpeechContext(Locale.US)))
                .sentences
                .single()
                .utterance.engineText
        assertFalse("adjacent inline code must not merge into foobar", compareUtterance.contains("foobar"))
        assertTrue(compareUtterance.contains("Compare foo bar."))

        val gitEntry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = "Run git status.",
                messageIdHex = "m2",
                projectionId = "p-adj-2",
                spokenTextSpans =
                    listOf(
                        span(0, 4, "b0/n0", 0, 4),
                        span(4, 7, "b0/n1", 0, 3),
                        span(7, 8, "b0/n2", 0, 1),
                        span(8, 14, "b0/n3", 0, 6),
                        span(14, 15, "b0/n4", 0, 1),
                    ),
                speechRoles =
                    mapOf(
                        "b0/n1" to SpeechSourceRun("b0/n1", "git", SpeechRole.InlineCode),
                        "b0/n3" to SpeechSourceRun("b0/n3", "status", SpeechRole.InlineCode),
                    ),
            )
        val gitUtterance =
            requireNotNull(gitEntry.prepareSpeech(SpeechContext(Locale.US)))
                .sentences
                .single()
                .utterance.engineText
        assertFalse("adjacent inline code must not merge into gitstatus", gitUtterance.contains("gitstatus"))
        assertTrue(gitUtterance.contains("Run git status."))
    }

    /** Verifies synthetic terminal punctuation after trailing inline code creates no extra sentence in LiteralCode. */
    @Test
    fun literalCodeTrailingInlineCodeDoesNotEmitSyntheticPeriodSentence() {
        val singleDoc =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(MarkdownInlineFfi.Text("Run "), MarkdownInlineFfi.Code("x")),
                        ),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(0),
            )
        val singlePrepared = prepareProjectionLiterally(singleDoc)
        assertEquals(listOf("Run", "x"), singlePrepared.sentences.map { it.utterance.engineText })

        val twoParaDoc =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(MarkdownInlineFfi.Text("Run "), MarkdownInlineFfi.Code("x")),
                        ),
                        MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Next."))),
                    ),
                truncated = false,
                blankLinesBefore = byteArrayOf(0, 1),
            )
        val twoParaPrepared = prepareProjectionLiterally(twoParaDoc)
        assertEquals(listOf("Run", "x", "Next."), twoParaPrepared.sentences.map { it.utterance.engineText })
    }

    private fun prepareProjectionLiterally(document: MarkdownDocumentFfi): PreparedSpeechMessage {
        val projection = markdownDocumentToSpeakableProjection(document)
        val entry =
            TtsSpeakableEntry(
                senderKey = "",
                senderDisplayName = "",
                text = projection.text,
                messageIdHex = "m-lit",
                projectionId = projection.projectionId,
                spokenTextSpans =
                    projection.spans.map { s ->
                        span(s.spokenStart, s.spokenEnd, s.leafId, s.visibleStart, s.visibleEnd)
                    },
                speechRoles = projection.speechRoles,
                visibleLeaves = projection.visibleLeaves,
            )
        return requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US, mode = SpeechMode.LiteralCode)))
    }

    private fun span(
        spokenStart: Int,
        spokenEnd: Int,
        leafId: String,
        visibleStart: Int,
        visibleEnd: Int,
    ) = TtsSpokenTextSpan(
        TtsTextRange(spokenStart, spokenEnd),
        TtsVisibleTextSpan(leafId, visibleStart, visibleEnd),
    )
}
