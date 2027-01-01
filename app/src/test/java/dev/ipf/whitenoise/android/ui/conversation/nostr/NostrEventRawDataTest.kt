package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.conversation.media.MEDIA_VIEWER_PAGE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class NostrEventRawDataTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun noteReaderShowsInertRawDataCopiesExactAcceptedJsonAndKeepsCopyReference() {
        val rawJson =
            """{"id":"$NOTE_ID","pubkey":"$AUTHOR_KEY","created_at":1765000000,"kind":1,""" +
                """"tags":[["t","whitenoise"],["r","https://example.invalid/note"]],""" +
                """"content":"Check https://example.invalid and [link](https://example.invalid) verbatim.",""" +
                """"sig":"$NOTE_SIG"}"""
        val event =
            NostrEvent(
                id = NOTE_ID,
                pubkey = AUTHOR_KEY,
                createdAt = 1_765_000_000L,
                kind = 1,
                tags = listOf(listOf("t", "whitenoise"), listOf("r", "https://example.invalid/note")),
                content = "Check https://example.invalid and [link](https://example.invalid) verbatim.",
                sig = NOTE_SIG,
            )
        val card = event.toCardModel(rawJson = rawJson)
        var referenceCopies = 0

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document = mdParagraphDoc(event.content),
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onCopyReference = { referenceCopies++ },
                    onOpenExternal = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        assertEquals(1, referenceCopies)

        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
        composeRule.onNodeWithText(string(R.string.nostr_event_data_title)).assertIsDisplayed()
        composeRule.onNodeWithText(NOTE_ID).assertIsDisplayed()
        composeRule.onNodeWithText(AUTHOR_KEY).assertIsDisplayed()
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText(formatEventCreatedAtUtc(1_765_000_000L)).assertIsDisplayed()

        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(NOTE_SIG))
        composeRule.onNodeWithText(NOTE_SIG).assertIsDisplayed()

        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(event.content))
        val renderedContent = renderedText(event.content)
        assertTrue(renderedContent.getLinkAnnotations(0, renderedContent.length).isEmpty())

        val expectedTag = """["r","https://example.invalid/note"]"""
        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(expectedTag))
        val renderedTag = renderedText(expectedTag)
        assertTrue(renderedTag.getLinkAnnotations(0, renderedTag.length).isEmpty())

        composeRule.onNodeWithTag(NOSTR_EVENT_COPY_JSON_TAG).performClick()
        assertEquals(rawJson, clipboardText())

        composeRule.onNodeWithContentDescription(string(R.string.back)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        assertEquals(2, referenceCopies)
    }

    /** Returning to the same article preserves the user's request for later images. */
    @Test
    @Config(qualifiers = "en-w400dp-h650dp-mdpi")
    fun eventDataRoundTripRetainsArticleImageRequest() {
        val event =
            NostrEvent(
                NOTE_ID,
                AUTHOR_KEY,
                1_765_000_000L,
                30_023,
                listOf(listOf("d", "article")),
                "Article",
                NOTE_SIG,
            )
        val firstUrl = "https://images.example/before-data.png"
        val laterUrl = "https://images.example/after-data.png"
        val first = mdParagraph(mdImage(firstUrl, alt = "First photo"))
        val last = mdParagraph(mdImage(laterUrl, alt = "Later photo"))
        val filler = List(12) { mdParagraph("Context in between the photos. ".repeat(9)) }
        val document = mdDoc(listOf(first) + filler + last)
        val png =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
        val requests = CopyOnWriteArrayList<String>()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            requests += url
            png
        }
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    NostrEventReaderScreen(
                        card = event.toCardModel(),
                        document = document,
                        parsing = false,
                        authorDisplayName = { "Alex" },
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                        onDismiss = {},
                    )
                }
            }
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).performClick()
            val firstPhoto = hasContentDescription("First photo") and hasClickAction()
            composeRule.waitUntil(10_000) { composeRule.onAllNodes(firstPhoto).fetchSemanticsNodes().isNotEmpty() }
            composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
            composeRule.onNodeWithText(string(R.string.nostr_event_data_title)).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(string(R.string.back)).performClick()
            assertEquals(listOf(firstUrl), requests.toList())
            composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToIndex(filler.size + 2)
            val laterPhoto = hasContentDescription("Later photo") and hasClickAction()
            composeRule.waitUntil(10_000) {
                laterUrl in requests && composeRule.onAllNodes(laterPhoto).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(laterPhoto).assertIsDisplayed().performTouchInput { click() }
            composeRule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).assertIsDisplayed()
            assertEquals(listOf(firstUrl, laterUrl), requests.toList())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    @Test
    fun gitEventDisplaysUnknownTagsAsInertTextAndCopiesCompleteJson() {
        val unknownTag = listOf("x-custom-meta", "alpha", "https://example.invalid/custom")
        val event =
            NostrEvent(
                id = GIT_ID,
                pubkey = AUTHOR_KEY,
                createdAt = 1_765_100_000L,
                kind = 1617,
                tags =
                    listOf(
                        listOf("subject", "Preserve raw tags"),
                        listOf("r", "https://example.invalid/repo"),
                        unknownTag,
                    ),
                content = "diff --git a/file.kt b/file.kt\n-old\n+new",
                sig = GIT_SIG,
            )
        val acceptedJson = event.toJson()
        val card = event.toCardModel(rawJson = acceptedJson)

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onCopyReference = {},
                    onOpenExternal = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
        val expectedUnknownTag = formatRawTagLine(unknownTag)
        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(expectedUnknownTag))
        composeRule.onNodeWithText(expectedUnknownTag).assertIsDisplayed()
        val renderedUnknownTag = renderedText(expectedUnknownTag)
        assertTrue(renderedUnknownTag.getLinkAnnotations(0, renderedUnknownTag.length).isEmpty())

        composeRule.onNodeWithTag(NOSTR_EVENT_COPY_JSON_TAG).performClick()
        val copied = clipboardText()
        assertEquals(acceptedJson, copied)
        assertTrue(copied.contains("x-custom-meta"))
        assertTrue(copied.contains(GIT_SIG))
    }

    @Test
    fun largeAcceptedPayloadChunksWithoutTruncationAndCopiesCompleteJson() {
        val tail = "FINAL_PAYLOAD_MARKER_5160"
        val largeContent = "Line of accepted event payload.\n".repeat(750) + tail
        val tags = (0 until 40).map { index -> listOf("x-tag-$index", "value-$index") }
        val event =
            NostrEvent(
                id = NOTE_ID,
                pubkey = AUTHOR_KEY,
                createdAt = 1_765_200_000L,
                kind = 1,
                tags = tags,
                content = largeContent,
                sig = NOTE_SIG,
            )
        val rawJson = event.toJson()
        assertEquals(largeContent, chunkRawEventText(largeContent).joinToString(""))

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventRawDataView(
                    rawData = event.toRawData(rawJson = rawJson),
                    onBack = {},
                    onCopyJson = {
                        val manager =
                            ApplicationProvider
                                .getApplicationContext<Context>()
                                .getSystemService(ClipboardManager::class.java)
                        manager.setPrimaryClip(android.content.ClipData.newPlainText("Nostr event JSON", rawJson))
                    },
                )
            }
        }

        val lastTagLine = formatRawTagLine(tags.last())
        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(tail, substring = true))
        composeRule.onNodeWithText(tail, substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag(NOSTR_EVENT_DATA_BODY_TAG).performScrollToNode(hasText(lastTagLine))
        composeRule.onNodeWithText(lastTagLine).assertIsDisplayed()

        composeRule.onNodeWithTag(NOSTR_EVENT_COPY_JSON_TAG).performClick()
        assertEquals(rawJson, clipboardText())
    }

    @Test
    fun unavailableOrMissingRawEventDataDoesNotOfferViewEventDataAction() {
        val cardWithoutRawData =
            NostrEventCardModel(
                kind = NostrEventCardKind.Note,
                eventIdHex = NOTE_ID,
                authorPubkeyHex = AUTHOR_KEY,
                createdAt = 1_765_000_000L,
                eventKind = 1,
                title = null,
                summary = "Preview without raw payload",
                readerBody = "Preview without raw payload",
                rawEventData = null,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = cardWithoutRawData,
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onCopyReference = {},
                    onOpenExternal = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_view_data)).assertDoesNotExist()
    }

    @Test
    fun switchingEventsResetsRawDataViewAndCopiesOnlyNewEventJson() {
        val firstEvent =
            NostrEvent(
                id = NOTE_ID,
                pubkey = AUTHOR_KEY,
                createdAt = 1_765_000_000L,
                kind = 1,
                tags = listOf(listOf("t", "first")),
                content = "First event content",
                sig = NOTE_SIG,
            )
        val secondEvent =
            NostrEvent(
                id = GIT_ID,
                pubkey = SECOND_AUTHOR_KEY,
                createdAt = 1_765_300_000L,
                kind = 1621,
                tags = listOf(listOf("x-second", "only-second")),
                content = "Second event content",
                sig = GIT_SIG,
            )
        val secondJson = secondEvent.toJson()
        var currentCard by mutableStateOf(firstEvent.toCardModel(rawJson = firstEvent.toJson()))

        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = currentCard,
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onCopyReference = {},
                    onOpenExternal = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
        composeRule.onNodeWithText(NOTE_ID).assertIsDisplayed()

        composeRule.runOnUiThread {
            currentCard = secondEvent.toCardModel(rawJson = secondJson)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(string(R.string.nostr_event_data_title)).assertDoesNotExist()
        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
        composeRule.onNodeWithText(GIT_ID).assertIsDisplayed()
        composeRule.onNodeWithText(NOTE_ID).assertDoesNotExist()

        composeRule.onNodeWithTag(NOSTR_EVENT_COPY_JSON_TAG).performClick()
        assertEquals(secondJson, clipboardText())
    }

    @Test
    fun chunkingPreservesUtf16SurrogatePairsAcrossBoundaries() {
        val text = "a".repeat(2047) + "\uD83D\uDE80" + "tail"
        val chunks = chunkRawEventText(text)
        assertEquals(2, chunks.size)
        assertEquals("a".repeat(2047), chunks[0])
        assertEquals("\uD83D\uDE80tail", chunks[1])
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun returningFromEventDataPreservesReaderScrollPosition() {
        val tail = "READER_TAIL_MARKER_5160"
        val paragraphs =
            (1..80).joinToString("\n\n") { "Paragraph $it with enough detail to scroll the reader." }
        val body = "$paragraphs\n\n$tail"
        val event =
            NostrEvent(
                id = NOTE_ID,
                pubkey = AUTHOR_KEY,
                createdAt = 1_765_000_000L,
                kind = 1,
                tags = emptyList(),
                content = body,
                sig = NOTE_SIG,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = event.toCardModel(rawJson = event.toJson()),
                    document = null,
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onCopyReference = {},
                    onOpenExternal = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText(tail, substring = true))
        composeRule.onNodeWithText(tail, substring = true).assertIsDisplayed()

        composeRule.onNodeWithTag(NOSTR_EVENT_VIEW_DATA_TAG).performClick()
        composeRule.onNodeWithText(string(R.string.nostr_event_data_title)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.back)).performClick()

        composeRule.onNodeWithText(tail, substring = true).assertIsDisplayed()
    }

    private fun renderedText(text: String): AnnotatedString {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
        return layouts.single().layoutInput.text
    }

    private fun clipboardText(): String {
        val manager =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSystemService(ClipboardManager::class.java)
        val clip = manager.primaryClip
        val item = clip?.getItemAt(0)
        return item?.text?.toString().orEmpty()
    }

    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)

    private companion object {
        val NOTE_ID = "a".repeat(64)
        val GIT_ID = "c".repeat(64)
        val AUTHOR_KEY = "b".repeat(64)
        val SECOND_AUTHOR_KEY = "d".repeat(64)
        val NOTE_SIG = "e".repeat(128)
        val GIT_SIG = "f".repeat(128)
    }
}
