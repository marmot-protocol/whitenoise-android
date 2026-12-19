package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListDraftPreviewFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.SnippetHighlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRowNativeProjectionTest {
    /** Native draft text overrides stale Android-owned draft state. */
    @Test fun nativeDraftPreviewWinsOverLegacyDraftState() {
        val item =
            ChatRowPortFixtures
                .item()
                .copy(
                    selectedPreview =
                        SelectedChatPreviewFfi.Draft(
                            ChatListDraftPreviewFfi(
                                text = "native draft",
                                textTruncated = false,
                                attachmentCount = 0uL,
                                attachmentKind = null,
                            ),
                        ),
                )
        assertEquals("native draft", chatRowDraftPreviewText(item, legacyDraft = "legacy draft"))
    }

    /** Rows without native selection retain legacy draft compatibility. */
    @Test fun absentNativePreviewRetainsLegacyRowCompatibility() {
        val item = ChatRowPortFixtures.item()
        assertEquals("legacy draft", chatRowDraftPreviewText(item, legacyDraft = "legacy draft"))
        assertNull(chatRowDraftPreviewText(item, legacyDraft = ""))
    }

    @Test fun authoritativeNonDraftPreviewSuppressesStaleLegacyDraft() {
        val message = ChatRowPortFixtures.item().copy(selectedPreview = SelectedChatPreviewFfi.Message)
        val invitation = ChatRowPortFixtures.item().copy(selectedPreview = SelectedChatPreviewFfi.Invitation)
        val empty = ChatRowPortFixtures.item().copy(selectedPreview = SelectedChatPreviewFfi.Empty)
        assertNull(chatRowDraftPreviewText(message, legacyDraft = "stale"))
        assertNull(chatRowDraftPreviewText(invitation, legacyDraft = "stale"))
        assertNull(chatRowDraftPreviewText(empty, legacyDraft = "stale"))
    }

    /** Native attachment-only drafts remain authoritative over the prior message. */
    @Test fun attachmentOnlyNativeDraftRemainsPresent() {
        val item =
            ChatRowPortFixtures.item().copy(
                selectedPreview =
                    SelectedChatPreviewFfi.Draft(
                        ChatListDraftPreviewFfi(
                            text = "",
                            textTruncated = false,
                            attachmentCount = 2uL,
                            attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                        ),
                    ),
            )
        val draft = requireNotNull(chatRowDraftPreview(item, legacyDraft = "stale"))
        assertNull(draft.text)
        assertEquals(ChatListAttachmentKindFfi.PHOTO, draft.attachmentKind)
        assertEquals(2u, draft.attachmentCount)
    }

    /** Resource trimming restores Latin spacing without adding it after full-width punctuation. */
    @Test fun localizedDraftPrefixUsesNaturalSpacing() {
        assertEquals("Draft: Photo", chatRowDraftText("Draft:", "Photo"))
        assertEquals("草稿：照片", chatRowDraftText("草稿：", "照片"))
    }

    /** Projects only the selected draft's mention ranges, replacing incomplete tokens with `@…` (#5662). */
    @Test fun draftMentionsOnlyDecodeCompleteReferencesAndPreserveSurroundingText() {
        val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val cutNpub = "npub1zyg3zyg3zyg3zyg3"
        val text = "@$npub, ask @$npub about @$cutNpub"
        val mentions =
            chatDraftMentions(text) { reference ->
                check(reference == npub) { "Decoded an incomplete or unrelated reference: $reference" }
                "contact"
            }
        assertEquals("@Sam, ask @Sam about @\u2026", chatDraftMentionText(text, mentions) { "Sam" })
    }

    /** Non-word-boundary prefixes and bare prefixes never trigger draft or snippet mention parsing. */
    @Test fun firstPickerMentionStartIgnoresNonBoundaryAndBarePrefixes() {
        assertEquals(-1, firstPickerMentionStart("email@npub1qqqq"))
        assertEquals(-1, firstPickerMentionStart("@npub1"))
        assertEquals(-1, firstPickerMentionStart("@npub1!"))
        assertEquals(6, firstPickerMentionStart("hello @npub1qqq"))
        assertEquals(-1, firstPickerMentionStart("\u2026@npub1qqq"))
        assertEquals(1, firstPickerMentionStart("\u2026@npub1qqq", allowLeadingEllipsis = true))
    }

    /** Global search snippets resolve mentions, abbreviate cut tokens, and avoid double ellipses. */
    @Test fun searchSnippetMentionsResolveLabelsAndClippedEllipses() {
        val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val cutNpub = "npub1zyg3zyg3zyg3zyg3"

        val ellipsisText = "\u2026@$npub and @$cutNpub"
        val ellipsisMentions =
            searchSnippetMentions(ellipsisText) { reference ->
                check(reference == npub) { "Decoded cut reference: $reference" }
                "sam-hex"
            }
        val ellipsisResolved =
            resolveSearchSnippetMentions(SnippetHighlight(ellipsisText, 0, 0), ellipsisMentions) { "Sam" }
        assertEquals("\u2026@Sam and @npub1zyg...", ellipsisResolved.text)
        assertEquals(0 to 0, ellipsisResolved.highlightStart to ellipsisResolved.highlightEnd)

        val afterText = "hi @$npub meet soon"
        val afterStart = afterText.indexOf("meet")
        val pending = abbreviatedPendingSnippet(SnippetHighlight(afterText, afterStart, afterStart + 4))
        assertEquals("hi @npub180c... meet soon", pending.text)
        assertEquals("meet", pending.text.substring(pending.highlightStart, pending.highlightEnd))

        val rightClipped = "\u2026 @$cutNpub\u2026"
        val rightClippedResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(rightClipped, 0, 0),
                searchSnippetMentions(rightClipped) { null },
            ) { "Sam" }
        assertEquals("\u2026 @npub1zyg\u2026", rightClippedResolved.text)
        assertTrue(
            "right-clipped mention must not show double ellipsis",
            !rightClippedResolved.text.endsWith("...\u2026"),
        )
    }

    /** Rewriting search snippet mentions preserves highlight offsets before, after, inside, and across chips. */
    @Test fun searchSnippetMentionsPreserveHighlightOffsetsAcrossRewrites() {
        val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val decode: (String) -> String? = { if (it == npub) "sam-hex" else null }

        val afterText = "hi @$npub meet soon"
        val afterStart = afterText.indexOf("meet")
        val afterResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(afterText, afterStart, afterStart + 4),
                searchSnippetMentions(afterText, decodeNpub = decode),
            ) { "Sam" }
        assertEquals("hi @Sam meet soon", afterResolved.text)
        assertEquals("meet", afterResolved.text.substring(afterResolved.highlightStart, afterResolved.highlightEnd))

        val overlapText = "ping @$npub now"
        val overlapStart = overlapText.indexOf("npub1")
        val overlapResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(overlapText, overlapStart, overlapStart + 5),
                searchSnippetMentions(overlapText, decodeNpub = decode),
            ) { "Sam" }
        assertEquals("ping @Sam now", overlapResolved.text)
        assertEquals(
            "@Sam",
            overlapResolved.text.substring(overlapResolved.highlightStart, overlapResolved.highlightEnd),
        )

        val multiText = "@$npub and @$npub meet at 5\u2026"
        val multiStart = multiText.indexOf("meet")
        val multiResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(multiText, multiStart, multiStart + 4),
                searchSnippetMentions(multiText, decodeNpub = decode),
            ) { "Sam" }
        assertEquals("@Sam and @Sam meet at 5\u2026", multiResolved.text)
        assertEquals("meet", multiResolved.text.substring(multiResolved.highlightStart, multiResolved.highlightEnd))

        val spanText = "ask @$npub today"
        val spanResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(spanText, 0, spanText.length),
                searchSnippetMentions(spanText, decodeNpub = decode),
            ) { "Sam" }
        assertEquals("ask @Sam today", spanResolved.text)
        assertEquals(
            "ask @Sam today",
            spanResolved.text.substring(spanResolved.highlightStart, spanResolved.highlightEnd),
        )
    }

    /** Prose and details mentions resolve via MDK tokens while fenced code-block mentions stay raw. */
    @Test fun searchSnippetLeavesCodeBlockMentionRawAndResolvesParsedMentions() {
        val codeNpub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val proseNpub = "npub1" + "q".repeat(58)
        val detailsNpub = "npub1" + "r".repeat(58)
        val source = "hi @$proseNpub @$detailsNpub\n```\n@$codeNpub\n```"
        val proseMention = MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, proseNpub))
        val detailsMention =
            MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, detailsNpub))
        val tokens =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(listOf(proseMention)),
                        MarkdownBlockFfi.Details(
                            summary = emptyList(),
                            open = false,
                            body = listOf(MarkdownBlockFfi.Paragraph(listOf(detailsMention))),
                            blankLinesBefore = ByteArray(1),
                        ),
                        MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", "@$codeNpub"),
                    ),
                truncated = false,
                blankLinesBefore = ByteArray(3),
            )
        val record =
            GlobalSearchTestFixtures
                .record(group = "group-1", id = "code-mention", at = 1_700_000_000uL, text = source)
                .copy(contentTokens = tokens)
        val result =
            checkNotNull(
                GlobalSearchResultsQuery(needle = "hi").admit(record, hiddenIds = { emptySet() }, nowMillis = 0L),
            )
        assertEquals(setOf(proseNpub, detailsNpub), result.mentionBech32s)
        val snippetText = "hi @$proseNpub @$detailsNpub @$codeNpub"
        val mentions =
            searchSnippetMentions(snippetText, result.mentionBech32s) { ref ->
                when (ref) {
                    proseNpub -> "prose-hex"
                    detailsNpub -> "details-hex"
                    else -> "code-hex"
                }
            }
        val resolved =
            resolveSearchSnippetMentions(SnippetHighlight(snippetText, 0, 2), mentions) { id ->
                if (id == "prose-hex") "Ada" else "Grace"
            }
        assertEquals("hi @Ada @Grace @$codeNpub", resolved.text)
    }

    /** Synchronous preview gating agrees with MentionComposer.chipRanges across boundaries and Bech32 edge cases. */
    @Test fun firstPickerMentionStartMatchesChipRangesAcrossBoundariesAndAlphabet() {
        val cases =
            listOf(
                "",
                "plain text",
                "@npub1",
                "email@npub1qqqq",
                "(@npub1qqqq)",
                "hi.@npub1qqqq",
                "@npub11",
                "@npub1b",
                "@npub1i",
                "@npub1o",
                "@npub1Q",
                "@NPUB1qqqq",
                "@npub1q",
                "hi @npub1qqqq",
                "hi\n@npub1qqqq",
                "hi\t@npub1qqqq",
                "\u2026@npub1qqqq",
            )
        for (sample in cases) {
            assertEquals(
                "firstPickerMentionStart disagreed with chipRanges for '$sample'",
                MentionComposer.chipRanges(sample).isNotEmpty(),
                firstPickerMentionStart(sample) >= 0,
            )
        }
        assertEquals(1, firstPickerMentionStart("\u2026@npub1qqqq", allowLeadingEllipsis = true))
        assertEquals(-1, firstPickerMentionStart("\u2026@npub1qqqq", allowLeadingEllipsis = false))
    }
}
