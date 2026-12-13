package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies NIP-84 kind 9802 highlight parsing, mention separation, safety bounds, and reader UX (#5168). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NostrHighlightCardTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun ordinaryHighlightExtractsQuoteContextCommentAuthorAndSource() {
        val authorPk = "1".repeat(64)
        val event =
            highlightEvent(
                content = "Privacy is necessary for an open society in the electronic age.",
                tags =
                    listOf(
                        listOf(
                            "context",
                            "Privacy is necessary for an open society in the electronic age. Privacy is not secrecy.",
                        ),
                        listOf("comment", "Still relevant decades later."),
                        listOf("p", authorPk, "", "author"),
                        listOf("r", "https://example.org/essays/privacy", "source"),
                        listOf("a", "30023:$authorPk:cypherpunk-manifesto", "", "source"),
                    ),
            )
        val card = event.toCardModel()
        assertEquals(NostrEventCardKind.Highlight, card.kind)
        assertTrue(card.literalReaderBody)
        assertTrue(card.imageUrls.isEmpty())
        assertNull(card.mediaUrl)
        val highlight = requireNotNull(card.highlight)
        assertEquals("Privacy is necessary for an open society in the electronic age.", highlight.quote)
        assertEquals(
            "Privacy is necessary for an open society in the electronic age. Privacy is not secrecy.",
            highlight.context,
        )
        assertEquals("Still relevant decades later.", highlight.comment)
        assertEquals(listOf(authorPk), highlight.attributedPubkeys)
        assertEquals("https://example.org/essays/privacy", highlight.sourceUrl)
        assertEquals("example.org/essays/privacy", highlight.sourceUrlLabel)
        assertEquals("30023:$authorPk:cypherpunk-manifesto", highlight.sourceEventRef)
        assertEquals("cypherpunk-manifesto", highlight.sourceEventLabel)
    }

    @Test
    fun mentionsAreNeverTreatedAsDeclaredSourcesOrAttributedAuthors() {
        val mentionPk = "2".repeat(64)
        val unmarkedPk = "3".repeat(64)
        val authorPk = "4".repeat(64)
        val mentionEventId = "5".repeat(64)

        val mentionNoRelayPk = "6".repeat(64)
        val mentionNoRelayEventId = "7".repeat(64)

        val mentionOnly =
            highlightEvent(
                content = "Quoted line",
                tags =
                    listOf(
                        listOf("p", mentionPk, "", "mention"),
                        listOf("p", mentionNoRelayPk, "mention"),
                        listOf("r", "https://mentioned.example/unrelated", "mention"),
                        listOf("r", "Mentioned citation", "mention"),
                        listOf("e", mentionEventId, "", "mention"),
                        listOf("e", mentionNoRelayEventId, "mention"),
                        listOf("a", "30023:$mentionPk:mentioned-post", "", "mention"),
                        listOf("a", "30023:$mentionNoRelayPk:mentioned-no-relay", "mention"),
                    ),
            ).toCardModel().highlight!!

        assertTrue(mentionOnly.attributedPubkeys.isEmpty())
        assertNull(mentionOnly.sourceUrl)
        assertNull(mentionOnly.sourceEventRef)
        assertNull(mentionOnly.sourceCitation)

        val roleOmitted =
            highlightEvent(
                content = "Quoted line",
                tags =
                    listOf(
                        listOf("p", mentionPk, "wss://relay.example", "mention"),
                        listOf("p", mentionNoRelayPk, "mention"),
                        listOf("p", unmarkedPk, "wss://relay.example"),
                        listOf("p", authorPk),
                    ),
            ).toCardModel().highlight!!

        assertEquals(listOf(unmarkedPk, authorPk), roleOmitted.attributedPubkeys)

        val conflicting =
            highlightEvent(
                content = "Quoted line",
                tags =
                    listOf(
                        listOf("r", "https://mentioned.example/noise", "mention"),
                        listOf("r", "https://unmarked.example/fallback"),
                        listOf("r", "https://declared.example/source", "source"),
                        listOf("p", mentionPk, "", "mention"),
                        listOf("p", authorPk, "", "editor"),
                        listOf("e", mentionEventId, "", "mention"),
                        listOf("a", "30023:$authorPk:actual-source", "", "source"),
                    ),
            ).toCardModel().highlight!!

        assertEquals(listOf(authorPk), conflicting.attributedPubkeys)
        assertEquals("https://declared.example/source", conflicting.sourceUrl)
        assertEquals("30023:$authorPk:actual-source", conflicting.sourceEventRef)
    }

    @Test
    fun malformedSourcesInvalidEventRefsAndHostileMediaTagsAreRejected() {
        val event =
            highlightEvent(
                content = "![evil](https://tracker.example/pixel.png) **plain quote**",
                tags =
                    listOf(
                        listOf("r", "javascript:alert(1)", "source"),
                        listOf("r", "http://insecure.example/page", "source"),
                        listOf("r", "https://bad.example/has space", "source"),
                        listOf("p", "not-a-hex-pubkey", "", "author"),
                        listOf("e", "short-event-id", "", "source"),
                        listOf("a", "not-a-kind:deadbeef:slug", "", "source"),
                        listOf("a", "30023:not-hex-pubkey:slug", "", "source"),
                        listOf("imeta", "url https://cdn.example/image.png", "m image/png"),
                        listOf("image", "https://cdn.example/banner.jpg"),
                    ),
            )
        val card = event.toCardModel()
        val highlight = requireNotNull(card.highlight)
        assertNull(highlight.sourceUrl)
        assertNull(highlight.sourceEventRef)
        assertNull(highlight.sourceCitation)
        assertTrue(highlight.attributedPubkeys.isEmpty())
        assertTrue(card.imageUrls.isEmpty())
        assertNull(card.mediaUrl)
        assertEquals("![evil](https://tracker.example/pixel.png) **plain quote**", highlight.quote)
    }

    @Test
    fun longAndPartialHighlightsRemainBoundedAndReadable() {
        val longQuote = "Q".repeat(900)
        val longCard = highlightEvent(content = longQuote, tags = emptyList()).toCardModel()
        assertEquals(420, longCard.summary?.length)
        assertEquals(900, longCard.highlight?.quote?.length)

        val contextOnly =
            highlightEvent(
                content = "   ",
                tags = listOf(listOf("context", "Context paragraph without main content.")),
            ).toCardModel()
        assertNull(contextOnly.highlight?.quote)
        assertEquals("Context paragraph without main content.", contextOnly.summary)
        assertTrue(contextOnly.highlight!!.hasReaderContent)
    }

    @Test
    fun cardAndReaderRenderLabeledSectionsAndGuardSourceOpenWithConfirmation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val authorPk = "a".repeat(64)
        val mentionPk = "b".repeat(64)
        val card =
            highlightEvent(
                content = "Decentralized protocols preserve user agency.",
                tags =
                    listOf(
                        listOf("context", "Full surrounding context for the quote."),
                        listOf("comment", "Key takeaway from chapter two."),
                        listOf("p", authorPk, "", "author"),
                        listOf("p", mentionPk, "", "mention"),
                        listOf("r", "https://mentioned.example/ignore", "mention"),
                        listOf("r", "https://docs.example.org/agency", "source"),
                    ),
            ).toCardModel()

        var openedReader: NostrEventCardModel? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    NostrEventCard(
                        state = NostrEventCardState.Loaded(card),
                        authorDisplayName = { pk ->
                            when (pk) {
                                authorPk -> "Ada Lovelace"
                                mentionPk -> "Mentioned User"
                                else -> "Highlighter"
                            }
                        },
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        onRetry = {},
                        onCopy = {},
                        onOpen = { openedReader = it },
                        onReadNote = { openedReader = it },
                    )
                }
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.nostr_event_type_highlight)).assertIsDisplayed()
        composeRule.onNodeWithTag(NOSTR_HIGHLIGHT_CARD_QUOTE_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Ada Lovelace · docs.example.org/agency").assertIsDisplayed()
        composeRule.onNodeWithTag(NOSTR_NOTE_PREVIEW_ACTION_TAG).performClick()
        assertNotNull(openedReader)
    }

    @Test
    fun readerRevealsSeparateLabelsAndRequiresWebLinkConfirmationBeforeOpeningSource() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val authorPk = "a".repeat(64)
        val card =
            highlightEvent(
                content = "Decentralized protocols preserve user agency.",
                tags =
                    listOf(
                        listOf("context", "Full surrounding context for the quote."),
                        listOf("comment", "Key takeaway from chapter two."),
                        listOf("p", authorPk, "", "author"),
                        listOf("r", "https://docs.example.org/agency", "source"),
                    ),
            ).toCardModel()

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document = null,
                    parsing = false,
                    authorDisplayName = { pk -> if (pk == authorPk) "Ada Lovelace" else "Highlighter" },
                    mentionDisplayName = { pk -> if (pk == authorPk) "Ada Lovelace" else null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_quote_label)).assertIsDisplayed()
        composeRule.onNodeWithText("Decentralized protocols preserve user agency.").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_context_label)).assertIsDisplayed()
        composeRule.onNodeWithText("Full surrounding context for the quote.").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_comment_label)).assertIsDisplayed()
        composeRule.onNodeWithText("Key takeaway from chapter two.").assertIsDisplayed()

        composeRule
            .onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            .performScrollToNode(hasTestTag(NOSTR_HIGHLIGHT_READER_SOURCE_TAG))
        composeRule.onNodeWithText("Ada Lovelace").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_copy_source)).performClick()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipItem = clipboard.primaryClip?.getItemAt(0)
        assertEquals("https://docs.example.org/agency", clipItem?.text?.toString())

        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_open_source)).performClick()
        composeRule.onNodeWithText("https://docs.example.org/agency").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
    }

    @Test
    fun nip01AuthorPubkeyInETagFourthSlotAndInvalidAddressKindsAreHandledCorrectly() {
        val authorPk = "a".repeat(64)
        val validEventId = "b".repeat(64)
        val mentionEventId = "c".repeat(64)
        val invalidAddressEvent =
            highlightEvent(
                content = "Fallback to unmarked e tag when a tag has non-addressable kind.",
                tags =
                    listOf(
                        listOf("a", "1:$authorPk:regular-note", "", "source"),
                        listOf("e", mentionEventId, "wss://relay.example", "mention"),
                        listOf("e", validEventId, "wss://relay.example", authorPk),
                    ),
            )
        val parsed = invalidAddressEvent.highlightContent()
        assertEquals(validEventId, parsed.sourceEventRef)

        val validAddress = "30023:$authorPk:essay-slug"
        val addressableEvent =
            highlightEvent(
                content = "Valid addressable a tag still wins.",
                tags =
                    listOf(
                        listOf("a", validAddress, "wss://relay.example", "source"),
                        listOf("e", validEventId, "wss://relay.example", authorPk),
                    ),
            )
        assertEquals(validAddress, addressableEvent.highlightContent().sourceEventRef)
        assertEquals("essay-slug", addressableEvent.highlightContent().sourceEventLabel)
    }

    @Test
    fun nonLinkIsbnAndPlainTextCitationSourcesRenderOnCardAndReaderWithoutOpenAction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val authorPk = "a".repeat(64)
        val isbnHighlight =
            highlightEvent(
                content = "Book passage from a printed volume.",
                tags =
                    listOf(
                        listOf("p", authorPk, "wss://relay.example"),
                        listOf("i", "isbn:9780765326355"),
                    ),
            ).toCardModel()
        assertEquals("isbn:9780765326355", isbnHighlight.highlight?.sourceCitation)
        assertNull(isbnHighlight.highlight?.sourceUrl)
        assertEquals(
            "Ada Lovelace · isbn:9780765326355",
            isbnHighlight.highlight?.cardSourceLine { "Ada Lovelace" },
        )

        val citationHighlight =
            highlightEvent(
                content = "Plain-text reference quote.",
                tags =
                    listOf(
                        listOf("r", "Ignored mention citation", "mention"),
                        listOf("r", "Meditations, Book IV, Section 3", "source"),
                    ),
            ).toCardModel()
        assertEquals("Meditations, Book IV, Section 3", citationHighlight.highlight?.sourceCitation)
        assertNull(citationHighlight.highlight?.sourceUrl)
        assertEquals(
            "Meditations, Book IV, Section 3",
            citationHighlight.highlight?.cardSourceLine { "" },
        )

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = isbnHighlight,
                    document = null,
                    parsing = false,
                    authorDisplayName = { pk -> if (pk == authorPk) "Ada Lovelace" else "Highlighter" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                )
            }
        }
        composeRule
            .onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            .performScrollToNode(hasTestTag(NOSTR_HIGHLIGHT_READER_SOURCE_TAG))
        composeRule.onNodeWithText("isbn:9780765326355").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_copy_source)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_open_source)).assertDoesNotExist()
    }

    @Test
    fun longSourceUrlShowsCompleteDestinationBeforeOpening() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tailMarker = "verify-complete-url-tail=9802"
        val longUrl = "https://docs.example.org/" + "deep-path-segment/".repeat(25) + "?$tailMarker"
        val card =
            highlightEvent(
                content = "Quoted text with a long source destination.",
                tags = listOf(listOf("r", longUrl, "source")),
            ).toCardModel()

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Highlighter" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                )
            }
        }
        composeRule
            .onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            .performScrollToNode(hasTestTag(NOSTR_HIGHLIGHT_READER_SOURCE_TAG))
        composeRule.onNodeWithText(context.getString(R.string.nostr_highlight_open_source)).performClick()
        composeRule.onNodeWithText(tailMarker, substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
    }

    private fun highlightEvent(
        content: String,
        tags: List<List<String>>,
    ): NostrEvent =
        NostrEvent(
            id = "f".repeat(64),
            pubkey = "0".repeat(64),
            createdAt = 1_750_000_000L,
            kind = KIND_HIGHLIGHT,
            tags = tags,
            content = content,
            sig = "9".repeat(128),
        )
}
