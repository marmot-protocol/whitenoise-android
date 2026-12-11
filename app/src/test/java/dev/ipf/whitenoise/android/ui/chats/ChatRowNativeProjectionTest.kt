package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListDraftPreviewFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.core.SnippetHighlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** Projects only the selected draft's mention ranges, including an abbreviated cut-off token. */
    @Test fun draftMentionsOnlyDecodeCompleteReferencesAndPreserveSurroundingText() {
        val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val cutNpub = "npub1zyg3zyg3zyg3zyg3"
        val text = "@$npub, ask @$npub about @$cutNpub"
        val mentions =
            chatDraftMentions(text) { reference ->
                check(reference == npub) { "Decoded an incomplete or unrelated reference: $reference" }
                "contact"
            }
        assertEquals("@Sam, ask @Sam about @npub1zyg...", chatDraftMentionText(text, mentions) { "Sam" })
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

    /** Search snippets resolve complete mentions, abbreviate cut tokens, and keep highlight ranges exact. */
    @Test fun searchSnippetMentionsResolveLabelsAndPreserveHighlightOffsets() {
        val npub = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val cutNpub = "npub1zyg3zyg3zyg3zyg3"

        // Highlight after mention shifts cleanly to match the target word.
        val afterText = "hi @$npub meet soon"
        val afterStart = afterText.indexOf("meet")
        val afterMentions = searchSnippetMentions(afterText) { if (it == npub) "sam-hex" else null }
        val afterResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(afterText, afterStart, afterStart + 4),
                afterMentions,
            ) { "Sam" }
        assertEquals("hi @Sam meet soon", afterResolved.text)
        assertEquals("meet", afterResolved.text.substring(afterResolved.highlightStart, afterResolved.highlightEnd))

        // Highlight before mention stays untouched; leading ellipsis before a mention still resolves.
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

        // Highlight inside a mention expands to cover the resolved display label.
        val overlapText = "ping @$npub now"
        val overlapStart = overlapText.indexOf("npub1")
        val overlapMentions = searchSnippetMentions(overlapText) { if (it == npub) "sam-hex" else null }
        val overlapResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(overlapText, overlapStart, overlapStart + 5),
                overlapMentions,
            ) { "Sam" }
        assertEquals("ping @Sam now", overlapResolved.text)
        assertEquals(
            "@Sam",
            overlapResolved.text.substring(overlapResolved.highlightStart, overlapResolved.highlightEnd),
        )

        // Two resolved mentions before the highlight and a trailing clipping ellipsis preserve exact alignment.
        val multiText = "@$npub and @$npub meet at 5\u2026"
        val multiStart = multiText.indexOf("meet")
        val multiMentions = searchSnippetMentions(multiText) { if (it == npub) "sam-hex" else null }
        val multiResolved =
            resolveSearchSnippetMentions(SnippetHighlight(multiText, multiStart, multiStart + 4), multiMentions) {
                "Sam"
            }
        assertEquals("@Sam and @Sam meet at 5\u2026", multiResolved.text)
        assertEquals("meet", multiResolved.text.substring(multiResolved.highlightStart, multiResolved.highlightEnd))

        // Highlight spanning across a mention expands cleanly without losing surrounding text.
        val spanText = "ask @$npub today"
        val spanResolved =
            resolveSearchSnippetMentions(
                SnippetHighlight(spanText, 0, spanText.length),
                searchSnippetMentions(spanText) { if (it == npub) "sam-hex" else null },
            ) { "Sam" }
        assertEquals("ask @Sam today", spanResolved.text)
        assertEquals(
            "ask @Sam today",
            spanResolved.text.substring(spanResolved.highlightStart, spanResolved.highlightEnd),
        )

        // Pending abbreviation keeps the matched word and its bold highlight visible before decoding lands.
        val pending = abbreviatedPendingSnippet(SnippetHighlight(afterText, afterStart, afterStart + 4))
        assertEquals("hi @npub180c... meet soon", pending.text)
        assertEquals("meet", pending.text.substring(pending.highlightStart, pending.highlightEnd))
    }
}
