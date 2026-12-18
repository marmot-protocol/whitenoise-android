package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSpeakableTextTest {
    @Test fun formattingSyntaxIsRemovedWhileBlockBoundariesStaySpeakable() {
        val document =
            mdDoc(
                mdHeading(1u, "Status"),
                mdParagraph(mdText("This is "), mdStrong("important"), mdText(" and "), mdEmph("urgent")),
            )
        assertEquals("Status. This is important and urgent.", markdownDocumentToSpeakableText(document))
    }

    @Test fun linksSpeakNaturalLabelsAndImagesSpeakAltTextWithoutAnyUrl() {
        val document =
            mdParagraphDoc(
                mdText("before "),
                mdLink("https://example.com/docs", "documentation"),
                mdText(" "),
                mdLink("https://example.com"),
                mdText(" "),
                mdLink("https://example.com/empty", emptyList()),
                mdText(" "),
                mdAutolink("https://example.com/auto"),
                mdText(" after "),
                mdImage("https://example.com/cat.png", alt = "a cat"),
                mdImage("https://example.com/empty.png"),
            )
        assertEquals("before documentation after a cat.", markdownDocumentToSpeakableText(document))
    }

    @Test fun emailAutolinksSpeakTheAddressVisibleInTheBubble() {
        val document =
            mdParagraphDoc(
                mdText("Email me at "),
                mdAutolink(
                    url = "bob@example.com",
                    kind = MarkdownAutolinkKindFfi.EMAIL,
                    classification = MarkdownLinkDestinationKindFfi.CONTACT,
                ),
            )
        assertEquals("Email me at bob@example.com.", markdownDocumentToSpeakableText(document))
    }

    @Test fun urlShapedLinkLabelsContributeNoSpeech() {
        val document =
            mdParagraphDoc(
                mdLink("https://example.com/domain-label", "example.com/docs"),
                mdLink("https://nodejs.org", "Node.js"),
                mdText(" "),
                mdLink("https://vuejs.org", "Vue.js"),
            )
        assertEquals("Node.js Vue.js.", markdownDocumentToSpeakableText(document))
    }

    @Test fun literalTrailingCodePunctuationRemainsSpeakable() {
        val document = mdDoc(mdCodeBlock(content = "return value;", info = "kotlin"))
        assertEquals("return value;", markdownDocumentToSpeakableText(document))
    }

    @Test fun quotesListsCodeMathAndTablesKeepVisibleContentWithoutMarkers() {
        val document =
            mdDoc(
                mdQuote(mdParagraph("quoted")),
                mdBulletList(
                    mdListItem(mdParagraph("first item")),
                    mdListItem(mdParagraph("second item"), checked = true),
                ),
                mdCodeBlock(content = "val marker = \"* #\"\nprintln(marker)\n", info = "kotlin"),
                mdTable(
                    header = listOf(mdCell("h1"), mdCell("h2")),
                    rows = listOf(listOf(mdCell("c1"), mdCell("c2"))),
                ),
                MarkdownBlockFfi.MathBlock("x * y"),
            )
        assertEquals(
            "quoted. first item. second item. val marker = \"* #\" println(marker). h1. h2. c1. c2. x * y.",
            markdownDocumentToSpeakableText(document),
        )
    }

    @Test fun projectionUsesStableVisibleLeafCoordinatesAcrossListsCodeTablesAndMentions() {
        val alice = "npub1" + "q".repeat(58)
        val document =
            mdDoc(
                mdBulletList(mdListItem(mdParagraph("item"))),
                mdCodeBlock("code"),
                mdTable(header = listOf(mdCell("head")), rows = listOf(listOf(mdCell("cell")))),
                mdParagraph(mdMention(alice)),
            )
        val projection = markdownDocumentToSpeakableProjection(document = document, mentionDisplayName = { "Alice" })
        val repeated = markdownDocumentToSpeakableProjection(document = document, mentionDisplayName = { "Alice" })
        val renamed = markdownDocumentToSpeakableProjection(document = document, mentionDisplayName = { "Alicia" })
        assertEquals("item. code. head. cell. @Alice.", projection.text)
        assertEquals(
            listOf(
                SpeakableTextProjectionSpan(0, 4, "b0/i0/b0/n0", 0, 4),
                SpeakableTextProjectionSpan(6, 10, "b1/code", 0, 4),
                SpeakableTextProjectionSpan(12, 16, "b2/h0/n0", 0, 4),
                SpeakableTextProjectionSpan(18, 22, "b2/r0/c0/n0", 0, 4),
                SpeakableTextProjectionSpan(24, 30, "b3/n0", 0, 6),
            ),
            projection.spans,
        )
        assertTrue(projection.projectionId.isNotEmpty())
        assertEquals(projection.projectionId, repeated.projectionId)
        assertTrue(projection.projectionId != renamed.projectionId)
    }

    /** Speech uses the visible member/external username and omits unresolved identities rather than spelling keys. */
    @Test fun namedMentionsAreSpokenAndUnresolvedKeysAreOmitted() {
        val alice = "npub1" + "q".repeat(58)
        val bob = "npub1" + "p".repeat(58)
        val unknownMember = "npub1" + "z".repeat(58)
        val unknownNonMember = "npub1" + "x".repeat(58)
        val note = "note1" + "n".repeat(58)
        val document =
            mdParagraphDoc(
                mdMention(alice),
                mdText(" "),
                mdMention(bob),
                mdText(" "),
                mdMention(unknownMember),
                mdText(" "),
                mdMention(unknownNonMember),
                mdText(" "),
                mdNostrUri(note),
            )
        // A resolved mention is spoken by name. An unresolved key has no
        // readable form, so speech omits it exactly as it omits a bare URL;
        // the bubble still shows the shortened bech32, which is selectable.
        assertEquals(
            "@Alice @Bob.",
            markdownDocumentToSpeakableText(
                document = document,
                mentionDisplayName = {
                    when (it) {
                        alice -> "Alice"
                        bob -> "Bob"
                        else -> null
                    }
                },
            ),
        )
    }

    @Test fun singleWordLinesSpeakAndAnUnknownMentionKeepsItsLine() {
        val unknown = "npub1" + "w".repeat(58)
        val lines =
            mdParagraphDoc(
                mdText("First line here"),
                MarkdownInlineFfi.SoftBreak,
                mdText("Ok"),
                MarkdownInlineFfi.SoftBreak,
                mdText("Last line here"),
            )
        // A line carrying one word is still a sentence and must be spoken.
        assertEquals("First line here. Ok. Last line here.", markdownDocumentToSpeakableText(lines))
        val mentionOnly = mdParagraphDoc(mdMention(unknown))
        // Omitting the key silences a line that holds nothing else, so read
        // aloud simply pauses there. Naming the person generically keeps the
        // line audible without reciting the key.
        assertEquals("", markdownDocumentToSpeakableText(mentionOnly))
        assertEquals(
            "@Someone.",
            markdownDocumentToSpeakableText(document = mentionOnly, mentionDisplayName = { "Someone" }),
        )
    }

    @Test fun bareUrlsAreOmittedAndLineBreaksRemainSentenceBoundaries() {
        val document =
            mdParagraphDoc(
                mdText("Details: https://example.com/private?q=1"),
                MarkdownInlineFfi.HardBreak,
                mdText("Keep # and * literal"),
                MarkdownInlineFfi.SoftBreak,
                mdText("www.example.com"),
            )
        assertEquals("Details. Keep # and * literal.", markdownDocumentToSpeakableText(document))
        assertEquals(
            "Details. Keep # and * literal.",
            legacyTextToSpeakableText(
                "Details: https://example.com/private?q=1\nKeep # and * literal\nwww.example.com",
            ),
        )
    }

    @Test fun softBreaksRemainAnAudiblePause() {
        val document = mdParagraphDoc(mdText("hello"), MarkdownInlineFfi.SoftBreak, mdText("world"))
        assertEquals("hello. world.", markdownDocumentToSpeakableText(document))
    }

    @Test fun balancedUrlParenthesesAreOmittedWithoutLeakingPathText() {
        assertEquals("See now.", legacyTextToSpeakableText("See https://example.com/path_(detail) now"))
        assertEquals("See now.", legacyTextToSpeakableText("See (https://example.com/path) now"))
    }

    @Test fun malformedBreadthStopsAtTheGlobalNodeBudget() {
        val mentionParagraph = mdParagraph(mdMention("npub1" + "q".repeat(58)))
        val breadth = 600
        val repeatedItem = mdListItem(List(breadth) { mentionParagraph })
        val document = mdDoc(mdBulletList(List(breadth) { repeatedItem }), truncated = true)
        var resolverCalls = 0
        markdownDocumentToSpeakableText(
            document = document,
            mentionDisplayName = {
                resolverCalls++
                null
            },
        )
        assertTrue(resolverCalls <= MARKDOWN_SPEAKABLE_MAX_NODES)
    }

    @Test fun traversalDoesNotReadSiblingsAfterCharacterBudgetIsExhausted() {
        val oversized = mdParagraph("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH))
        val blocks =
            object : AbstractList<MarkdownBlockFfi>() {
                override val size = MARKDOWN_MAX_CONTAINER_SIBLINGS + 1

                override fun get(index: Int): MarkdownBlockFfi {
                    if (index == 0) return oversized
                    error("read a sibling after the traversal budget")
                }
            }
        val document = mdDoc(blocks = blocks, truncated = true)
        assertEquals("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH), markdownDocumentToSpeakableText(document))
    }

    @Test fun tableTraversalDoesNotReadRowsAfterHeaderExhaustsCharacterBudget() {
        val oversizedHeader = mdCell("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH))
        val rows =
            object : AbstractList<List<MarkdownTableCellFfi>>() {
                override val size = 1

                override fun get(index: Int): List<MarkdownTableCellFfi> {
                    error("read a table row after the traversal budget")
                }
            }
        val document = mdDoc(mdTable(header = listOf(oversizedHeader), rows = rows), truncated = true)
        assertEquals("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH), markdownDocumentToSpeakableText(document))
    }

    @Test fun singleEmojiIsNotFollowedBySyntheticPunctuation() {
        assertEquals("😀", markdownDocumentToSpeakableText(mdParagraphDoc("😀")))
    }

    @Test fun emojiSequencesAreNotFollowedBySyntheticPunctuation() {
        listOf("❤️", "👍🏽", "👨‍👩‍👧", "1️⃣").forEach { emoji ->
            assertEquals(emoji, legacyTextToSpeakableText(emoji))
        }
    }

    @Test fun textEndingInEmojiIsNotFollowedBySyntheticPunctuation() {
        assertEquals("Great job 😀", markdownDocumentToSpeakableText(mdParagraphDoc("Great job 😀")))
    }

    @Test fun authoredPunctuationAfterEmojiIsPreserved() {
        assertEquals("Nice 😀!", markdownDocumentToSpeakableText(mdParagraphDoc("Nice 😀!")))
    }

    @Test fun multiBlockEmojiContentKeepsBlockSeparationWithoutSyntheticSuffixes() {
        assertEquals("😀 👋", markdownDocumentToSpeakableText(mdDoc(mdParagraph("😀"), mdParagraph("👋"))))
    }

    @Test fun nonEmojiSymbolTerminalKeepsSyntheticPunctuationInBothProjections() {
        val symbolFinal = "Value ⌈"
        assertEquals("Value ⌈.", markdownDocumentToSpeakableText(mdParagraphDoc(symbolFinal)))
        assertEquals("Value ⌈.", legacyTextToSpeakableText(symbolFinal))
    }

    @Test fun plainCopyrightKeepsSyntheticPunctuationInBothProjections() {
        val text = "Value \u00A9"
        assertEquals("Value \u00A9.", legacyTextToSpeakableText(text))
        assertFalse(text.endsWithSpeakableEmojiSequence())
    }

    @Test fun copyrightWithEmojiPresentationOmitsSyntheticPunctuation() {
        val text = "Value \u00A9\uFE0F"
        assertEquals(text, legacyTextToSpeakableText(text))
        assertTrue(text.endsWithSpeakableEmojiSequence())
    }

    @Test fun textVariationSelectorDoesNotMakeEmojiTerminal() {
        val text = "Value \u00A9\uFE0E"
        assertEquals("Value \u00A9\uFE0E.", legacyTextToSpeakableText(text))
        assertFalse(text.endsWithSpeakableEmojiSequence())
    }

    @Test fun invalidTagSequencesDoNotPassTheEmojiSequencePredicate() {
        val blackFlagCancelOnly = speakableCodePoints(0x1F3F4, 0xE007F)
        val wrongBaseTagSequence = speakableCodePoints(0x1F600, 0xE0067, 0xE007F)
        assertFalse(blackFlagCancelOnly.endsWithSpeakableEmojiSequence())
        assertFalse(wrongBaseTagSequence.endsWithSpeakableEmojiSequence())
    }

    @Test fun doubleSkinToneModifierKeepsSyntheticPunctuation() {
        val text = speakableCodePoints(0x1F44D, 0x1F3FB, 0x1F3FC)
        assertEquals("Nice $text.", legacyTextToSpeakableText("Nice $text"))
        assertFalse(text.endsWithSpeakableEmojiSequence())
    }

    @Test fun oddRegionalIndicatorRunKeepsSyntheticPunctuation() {
        val text = "Flags ${speakableCodePoints(0x1F1E6, 0x1F1E7, 0x1F1E8)}"
        assertEquals("$text.", legacyTextToSpeakableText(text))
        assertFalse(text.endsWithSpeakableEmojiSequence())
    }

    @Test fun plainBlackFlagOmitsSyntheticPunctuationInBothProjections() {
        val blackFlag = speakableCodePoints(0x1F3F4)
        assertTrue(blackFlag.endsWithSpeakableEmojiSequence())
        assertEquals(blackFlag, markdownDocumentToSpeakableText(mdParagraphDoc(blackFlag)))
        assertEquals(blackFlag, legacyTextToSpeakableText(blackFlag))
    }

    @Test fun trailingWhitespaceAfterEmojiIsTrimmedWithoutSyntheticPunctuationInBothProjections() {
        val emojiWithWhitespace = "Great job 😀   "
        assertEquals("Great job 😀", markdownDocumentToSpeakableText(mdParagraphDoc(emojiWithWhitespace)))
        assertEquals("Great job 😀", legacyTextToSpeakableText(emojiWithWhitespace))
    }

    @Test fun subdivisionTagFlagTerminalOmitsSyntheticPunctuationInBothProjections() {
        val scotlandFlag = speakableCodePoints(0x1F3F4, 0xE0073, 0xE0063, 0xE0074, 0xE006C, 0xE007F)
        val speakableFlag = speakableCodePoints(0x1F3F4)
        assertTrue(scotlandFlag.endsWithSpeakableEmojiSequence())
        assertEquals(speakableFlag, markdownDocumentToSpeakableText(mdParagraphDoc(scotlandFlag)))
        assertEquals(speakableFlag, legacyTextToSpeakableText(scotlandFlag))
    }

    private fun speakableCodePoints(vararg codePoints: Int): String =
        codePoints.joinToString("") { codePoint ->
            String(Character.toChars(codePoint))
        }

    @Test fun legacyPlainFallbackMatchesMarkdownProjectionForEmojiFinalText() {
        val emojiFinal = "Great job 😀"
        assertEquals(
            markdownDocumentToSpeakableText(mdParagraphDoc(emojiFinal)),
            legacyTextToSpeakableText(emojiFinal),
        )
        assertEquals("Great job 😀", legacyTextToSpeakableText(emojiFinal))
    }

    @Test fun malformedDepthAndLargeLeafStayBoundedWithoutSplittingSurrogates() {
        var inline: MarkdownInlineFfi = mdText("should not escape depth limit")
        repeat(MARKDOWN_MAX_INLINE_DEPTH + 1) { inline = mdStrong(inline) }
        val deeplyNested = mdDoc(mdParagraph(inline), truncated = true)
        val oversized = mdDoc(mdParagraph("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH) + "😀"), truncated = true)
        assertEquals("", markdownDocumentToSpeakableText(deeplyNested))
        val projected = markdownDocumentToSpeakableText(oversized)
        assertTrue(projected.length <= MARKDOWN_SPEAKABLE_MAX_LENGTH)
        assertTrue(projected.lastOrNull()?.isHighSurrogate() != true)
    }

    @Test fun incompleteArrowAndDashCodeBlocksKeepCodeNarration() {
        listOf("value -> next\nplain prose", "---").forEach { content ->
            val projection = markdownDocumentToSpeakableProjection(mdDoc(mdCodeBlock(content)))
            assertEquals(
                SpeechRole.CodeBlock,
                projection.speechRoles.values
                    .single()
                    .role,
            )
        }
    }
}
