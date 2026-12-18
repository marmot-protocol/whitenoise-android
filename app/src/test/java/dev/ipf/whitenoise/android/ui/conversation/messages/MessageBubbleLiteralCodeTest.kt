package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.MARKDOWN_SPEAKABLE_MAX_LENGTH
import dev.ipf.whitenoise.android.ui.linkFixture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies projection-backed idle, edited, and translated literal-code eligibility and captured-hit routing. */
class MessageBubbleLiteralCodeTest {
    /** Idle messages with surviving code blocks, math blocks, or inline code enable Read code literally. */
    @Test
    fun idleDocumentsWithLiteralCodeOrMathBlocksAreEligibleAcrossContainers() {
        val eligibleDocs =
            listOf(
                doc(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kotlin", "val x = 1")),
                doc(MarkdownBlockFfi.MathBlock("a^2 + b^2 = c^2")),
                doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Code("foo()")))),
                nestedQuoteListDetailsDoc(),
                detailsSummaryCodeDoc(),
                tableCellInlineCodeDoc(),
            )
        eligibleDocs.forEach { document ->
            assertTrue(
                messageBubbleCanSpeakCodeLiterally(
                    deleted = false,
                    canSpeakAloud = true,
                    speakableProjection = null,
                    sourceText = "source",
                    displayedMarkdownDocument = document,
                    editedMarkdownDocument = null,
                    storedMarkdownDocument = emptyDoc(),
                    usesStoredContentTokens = true,
                ),
            )
        }
    }

    /** Plain prose, blank/truncated/clipped code, diagrams, inline math, and ineligible bubbles are excluded. */
    @Test
    fun proseBlankTruncatedClippedDiagramAndIneligibleMessagesDoNotOfferReadCodeLiterally() {
        val prose = doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Hello world"))))
        val blankCode = doc(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", "   \n"))
        val blankInline = doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Code("  "))))
        val validCode = doc(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", "x = 1"))
        val truncatedCode =
            MarkdownDocumentFfi(
                blocks = listOf(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kotlin", "val x = 1")),
                truncated = true,
                blankLinesBefore = byteArrayOf(),
            )
        val clippedAfterBudget =
            doc(
                MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("a".repeat(MARKDOWN_SPEAKABLE_MAX_LENGTH)))),
                MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kotlin", "val unreachable = 1"),
            )
        val untaggedDiagram =
            doc(
                MarkdownBlockFfi.CodeBlock(
                    MarkdownCodeBlockKindFfi.FENCED,
                    "",
                    "Client -> Server -> Store",
                ),
            )
        val inlineMathOnly = doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Math("x + 1"))))

        listOf(prose, blankCode, blankInline, truncatedCode, clippedAfterBudget, untaggedDiagram, inlineMathOnly)
            .forEach { document ->
                assertFalse(idleEligible(document))
            }
        assertFalse(
            messageBubbleCanSpeakCodeLiterally(
                deleted = true,
                canSpeakAloud = true,
                speakableProjection = null,
                sourceText = "x = 1",
                displayedMarkdownDocument = validCode,
                editedMarkdownDocument = null,
                storedMarkdownDocument = validCode,
                usesStoredContentTokens = true,
            ),
        )
        assertFalse(
            messageBubbleCanSpeakCodeLiterally(
                deleted = false,
                canSpeakAloud = false,
                speakableProjection = null,
                sourceText = "x = 1",
                displayedMarkdownDocument = validCode,
                editedMarkdownDocument = null,
                storedMarkdownDocument = validCode,
                usesStoredContentTokens = true,
            ),
        )
    }

    /** Inline empty delimiters stripped during normalization do not advertise Read code literally. */
    @Test
    fun emptyInlineDelimitersRemovedByNormalizationAreNotLiteralEligible() {
        val strippedDocs =
            listOf(
                doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Code("[]")))),
                doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Code("{}")))),
                doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Code("()")))),
                doc(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("See "),
                            MarkdownInlineFfi.Code("[]"),
                            MarkdownInlineFfi.Text(" and "),
                            MarkdownInlineFfi.Code("{}"),
                            MarkdownInlineFfi.Text(" or "),
                            MarkdownInlineFfi.Code("()"),
                            MarkdownInlineFfi.Text(" here."),
                        ),
                    ),
                ),
            )
        strippedDocs.forEach { document ->
            assertFalse("stripped inline delimiters must not be literal-eligible", idleEligible(document))
        }
    }

    /** Edited and translated idle messages resolve against the edited or stored AST without stale fallback. */
    @Test
    fun editedAndTranslatedIdleMessagesRespectCurrentMarkdownSource() {
        val codeDoc = doc(MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "kt", "println(1)"))
        val proseDoc = doc(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Plain text"))))

        // Translated unedited message (displayedMarkdownDocument == null) falls back to stored contentTokens.
        assertTrue(
            messageBubbleCanSpeakCodeLiterally(
                deleted = false,
                canSpeakAloud = true,
                speakableProjection = null,
                sourceText = "```kt\nprintln(1)\n```",
                displayedMarkdownDocument = null,
                editedMarkdownDocument = null,
                storedMarkdownDocument = codeDoc,
                usesStoredContentTokens = true,
            ),
        )
        // Translated edited message adding code uses editedMarkdownDocument.
        assertTrue(
            messageBubbleCanSpeakCodeLiterally(
                deleted = false,
                canSpeakAloud = true,
                speakableProjection = null,
                sourceText = "```kt\nprintln(1)\n```",
                displayedMarkdownDocument = null,
                editedMarkdownDocument = codeDoc,
                storedMarkdownDocument = proseDoc,
                usesStoredContentTokens = false,
            ),
        )
        // Translated edited message removing code must not leak stale pre-edit stored contentTokens.
        assertFalse(
            messageBubbleCanSpeakCodeLiterally(
                deleted = false,
                canSpeakAloud = true,
                speakableProjection = null,
                sourceText = "Plain text",
                displayedMarkdownDocument = null,
                editedMarkdownDocument = proseDoc,
                storedMarkdownDocument = codeDoc,
                usesStoredContentTokens = false,
            ),
        )
    }

    /** Action menu gates idle projection on menu expansion and routes through speakFromHere(literalCode = true). */
    @Test
    fun actionMenuShortCircuitsWhenClosedAndRoutesReadCodeLiterallyThroughSpeakFromHere() {
        val actionMenu =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleActionMenu.kt",
            )
        val readAloud =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleReadAloud.kt",
            )
        val speakGating =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleSpeakGating.kt",
            )
        assertTrue(
            "canSpeakCodeLiterally must memoize and gate on menuExpanded",
            "rememberCanSpeakCodeLiterally(menuExpanded" in actionMenu &&
                "menuExpanded && messageBubbleCanSpeakCodeLiterally(" in speakGating,
        )
        assertTrue(
            "onSpeakCodeLiterally must route through readAloud.speakFromHere(literalCode = true)",
            "readAloud.speakFromHere(literalCode = true)" in actionMenu,
        )
        assertFalse(
            "onSpeakCodeLiterally must not bypass speakFromHere via startSpeakAloud",
            "readAloud.startSpeakAloud(literalCode = true)" in actionMenu,
        )
        val rememberBody = speakGating.functionBody("rememberCanSpeakCodeLiterally")
        assertTrue(
            "rememberCanSpeakCodeLiterally must key on tts.usesStoredContentTokens",
            "tts.usesStoredContentTokens" in rememberBody,
        )
        val speakFromHere = readAloud.functionBody("speakFromHere")
        assertTrue("speakFromHere must forward literalCode", "literalCode = literalCode" in speakFromHere)
    }

    private fun idleEligible(document: MarkdownDocumentFfi): Boolean =
        messageBubbleCanSpeakCodeLiterally(
            deleted = false,
            canSpeakAloud = true,
            speakableProjection = null,
            sourceText = "source",
            displayedMarkdownDocument = document,
            editedMarkdownDocument = null,
            storedMarkdownDocument = emptyDoc(),
            usesStoredContentTokens = true,
        )

    private fun nestedQuoteListDetailsDoc(): MarkdownDocumentFfi =
        doc(
            MarkdownBlockFfi.BlockQuote(
                blocks =
                    listOf(
                        MarkdownBlockFfi.ListBlock(
                            kind = MarkdownListKindFfi.Bullet("-"),
                            tight = true,
                            items =
                                listOf(
                                    MarkdownListItemFfi(
                                        blocks =
                                            listOf(
                                                MarkdownBlockFfi.Details(
                                                    summary = listOf(MarkdownInlineFfi.Text("Details")),
                                                    open = false,
                                                    body =
                                                        listOf(
                                                            MarkdownBlockFfi.Paragraph(
                                                                listOf(
                                                                    MarkdownInlineFfi.Strong(
                                                                        listOf(MarkdownInlineFfi.Code("bar()")),
                                                                    ),
                                                                ),
                                                            ),
                                                        ),
                                                    blankLinesBefore = byteArrayOf(),
                                                ),
                                            ),
                                        checked = null,
                                        blankLinesBefore = byteArrayOf(),
                                    ),
                                ),
                        ),
                    ),
                blankLinesBefore = byteArrayOf(),
            ),
        )

    private fun detailsSummaryCodeDoc(): MarkdownDocumentFfi =
        doc(
            MarkdownBlockFfi.Details(
                summary = listOf(MarkdownInlineFfi.Code("summary()")),
                open = false,
                body = emptyList(),
                blankLinesBefore = byteArrayOf(),
            ),
        )

    private fun tableCellInlineCodeDoc(): MarkdownDocumentFfi =
        doc(
            MarkdownBlockFfi.Table(
                alignments = listOf(MarkdownAlignmentFfi.NONE),
                header = listOf(MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text("Col")))),
                rows =
                    listOf(
                        listOf(
                            MarkdownTableCellFfi(
                                listOf(
                                    linkFixture(
                                        dest = "https://example.com",
                                        title = null,
                                        children = listOf(MarkdownInlineFfi.Code("n!")),
                                        classification = MarkdownLinkDestinationKindFfi.WEB,
                                    ),
                                ),
                            ),
                        ),
                    ),
            ),
        )

    private fun emptyDoc(): MarkdownDocumentFfi = MarkdownDocumentFfi(emptyList(), false, byteArrayOf())

    private fun doc(vararg blocks: MarkdownBlockFfi): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks = blocks.toList(),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )
}
