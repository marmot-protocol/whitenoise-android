package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdCell
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdTable
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class NostrEventReaderTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun readerDiscoversBodyImagesWithoutAnInitialPublicImageFetch() {
        val downloads = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            byteArrayOf()
        }
        try {
            renderScreen(card = noteCard().copy(imageUrls = emptyList()), document = bodyImageDocument())
            composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(
                hasText(string(R.string.nostr_event_view_image)),
            )
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
            composeRule.runOnIdle { assertEquals(0, downloads.get()) }
        } finally {
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** One explicit request enables later lazy items, with no duplicate pane for the tagged image. */
    @Test
    fun oneTapLoadsImagesAtTheirAuthoredPositions() {
        val downloads = AtomicInteger()
        val png =
            java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
        val firstUrl = "https://images.example/first.png"
        val secondUrl = "https://images.example/second.png"
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            downloads.incrementAndGet()
            png
        }
        try {
            renderScreen(
                card = articleCard().copy(imageUrls = listOf(firstUrl)),
                document =
                    mdDoc(
                        mdParagraph("Before the first photo"),
                        mdParagraph(mdImage(firstUrl, alt = "First photo")),
                        mdParagraph("Between the photos"),
                        mdParagraph(mdImage(secondUrl, alt = "Second photo")),
                    ),
            )
            val viewLabel = string(R.string.nostr_event_view_image)
            val before = composeRule.onNodeWithText("Before the first photo")
            val between = composeRule.onNodeWithText("Between the photos")
            val first = composeRule.onAllNodesWithText(viewLabel)[0]
            assertTrue(before.fetchSemanticsNode().boundsInRoot.bottom <= first.fetchSemanticsNode().boundsInRoot.top)
            assertTrue(first.fetchSemanticsNode().boundsInRoot.bottom <= between.fetchSemanticsNode().boundsInRoot.top)
            composeRule.runOnIdle { assertEquals(0, downloads.get()) }

            first.performClick()
            val reader = composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            reader.performScrollToIndex(4)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription("Second photo").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription("Second photo").assertIsDisplayed()
            composeRule.onNodeWithText(viewLabel).assertDoesNotExist()
            composeRule.runOnIdle { assertEquals(2, downloads.get()) }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** A later pane can be composed in the same paragraph while still outside the viewport. */
    @Test
    @Config(qualifiers = "en-w400dp-h650dp-mdpi")
    fun readerDefersComposedImagesUntilTheyEnterTheViewport() {
        val firstUrl = "https://images.example/visible.png"
        val laterUrl = "https://images.example/outside-viewport.png"
        val requests = CopyOnWriteArrayList<String>()
        val png =
            java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            requests += url
            png
        }
        val spacer =
            List(42) { index ->
                listOf(mdText("Separator line ${index + 1}"), MarkdownInlineFfi.HardBreak)
            }.flatten()
        try {
            renderScreen(
                card = articleCard(),
                document =
                    mdDoc(
                        mdParagraph(
                            listOf(mdImage(firstUrl, alt = "Visible photo")) + spacer +
                                mdImage(laterUrl, alt = "Later photo"),
                        ),
                    ),
            )
            val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
            actions[0].assertIsDisplayed()
            actions[1].assertExists().assertIsNotDisplayed()
            assertTrue(requests.isEmpty())
            actions[0].performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription("Visible photo").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf(firstUrl), requests.toList())

            val reader = composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            repeat(4) { reader.performTouchInput { swipeUp() } }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription("Later photo").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription("Later photo").assertIsDisplayed()
            assertEquals(listOf(firstUrl, laterUrl), requests.toList())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** An authored URL label stays atomic across style runs even when it also appears in the event tags. */
    @Test
    fun formattedLiteralImageLinkReplacesItsTextAtTheAuthoredPosition() {
        val url = "https://images.example/formatted.png"
        val before = "Before the formatted image"
        val after = "After the formatted image"
        val formatted = mdLink(url, listOf(mdStrong("https://images.example/"), mdText("formatted.png")))
        renderScreen(
            card = articleCard().copy(imageUrls = listOf("https://IMAGES.example/formatted.png")),
            document = mdDoc(mdParagraph(mdText(before), mdStrong(formatted), mdText(after))),
        )
        val imageAction = composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        val imageBounds = imageAction.fetchSemanticsNode().boundsInRoot
        assertTrue(
            composeRule
                .onNodeWithText(before)
                .fetchSemanticsNode()
                .boundsInRoot.bottom <= imageBounds.top,
        )
        assertTrue(
            imageBounds.bottom <=
                composeRule
                    .onNodeWithText(after)
                    .fetchSemanticsNode()
                    .boundsInRoot.top,
        )
        composeRule.onNodeWithText(url).assertDoesNotExist()
    }

    /** The cover has one slot and the body retains all eight inline slots. */
    @Test
    @Config(qualifiers = "en-w400dp-h1400dp-mdpi")
    fun articleKeepsOneCoverAndEightInlineImages() {
        val links = List(MAX_READER_IMAGES + 1) { "https://images.example/budget-$it.png" }
        val cover = "https://images.example/separate-cover.png"
        val extraTag = "https://images.example/additional-tagged-image.png"
        val lead = "The article starts here"
        renderScreen(
            card = articleWithCover(cover, listOf("imeta", "url $extraTag", "m image/png")),
            document =
                mdDoc(
                    mdParagraph(lead),
                    mdParagraph(links.flatMap { listOf(mdLink(it), mdText(" ")) }),
                ),
        )

        val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        actions.assertCountEquals(MAX_READER_IMAGES + 1)
        val coverBounds = actions[0].fetchSemanticsNode().boundsInRoot
        val leadBounds = composeRule.onNodeWithText(lead).fetchSemanticsNode().boundsInRoot
        assertTrue(coverBounds.bottom <= leadBounds.top)
        composeRule.onNodeWithText(links.last(), substring = true).assertIsDisplayed()
    }

    /** A repeated authored cover remains a link after the first image pane. */
    @Test
    fun duplicateCoverLinkDoesNotProduceASecondPane() {
        val cover = "https://images.example/cover.png"
        val repeat = "https://IMAGES.example:443/cover.png"
        renderScreen(
            card = articleWithCover("https://images.example:443/cover.png"),
            document = mdDoc(mdParagraph(mdImage(cover)), mdParagraph(mdAutolink(repeat))),
        )
        composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(1)
        composeRule.onNodeWithText(repeat).assertIsDisplayed()
    }

    /** A linked image stays between its two text segments, and tapping either segment still confirms. */
    @Test
    fun linkedImageKeepsItsPlaceAndConfirmationInsideQuotes() {
        val destination = "https://images.example/destination"
        val before = "Text before"
        val after = "Text after"
        val image = mdImage("https://images.example/quoted-link.png")
        val link = mdLink(destination, listOf(mdText(before), image, mdText(after)))
        val quote = MarkdownBlockFfi.BlockQuote(listOf(mdParagraph(link)), byteArrayOf(0))
        renderScreen(card = articleCard(), document = mdDoc(quote))

        val opening = composeRule.onNodeWithText(before)
        val closing = composeRule.onNodeWithText(after)
        val pane = composeRule.onNodeWithText(string(R.string.nostr_event_view_image))
        assertTrue(opening.fetchSemanticsNode().boundsInRoot.bottom <= pane.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.bottom <= closing.fetchSemanticsNode().boundsInRoot.top)
        closing.performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).assertIsDisplayed()
    }

    @Test
    fun linkedImageBelowTheTextBudgetHasNoExtraLabel() {
        assertLongLinkedImageHasNoExtraLabel(READER_TEXT_BUDGET - 1)
    }

    @Test
    fun linkedImageAcrossTheTextBudgetHasNoExtraLabel() {
        assertLongLinkedImageHasNoExtraLabel(READER_TEXT_BUDGET)
    }

    private fun assertLongLinkedImageHasNoExtraLabel(labelLength: Int) {
        val description = "Photo description"
        val text = "Long link " + "a".repeat(labelLength - "Long link ".length)
        val image = mdImage("https://images.example/long-link.png", alt = description)
        val link = mdLink("https://images.example/destination", listOf(mdText(text), image))
        renderScreen(card = articleCard(), document = mdParagraphDoc(link))

        val reader = composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
        reader.performScrollToNode(hasText(text))
        composeRule.onNodeWithText(text).assertExists()
        val viewLabel = string(R.string.nostr_event_view_image)
        reader.performScrollToNode(hasText(viewLabel))
        composeRule.onAllNodesWithText(viewLabel).assertCountEquals(1)
        composeRule.onAllNodesWithText(description).assertCountEquals(0)
    }

    /** A quote reserves room for the image and the text below it while loading, failing, and displaying. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun quoteKeepsItsTextVisibleAcrossImageStates() {
        val tail = "The quote continues on this line."
        val photo = "Quoted photo"
        val image = mdParagraph(mdImage("https://images.example/quoted.png", alt = photo))
        val quote = MarkdownBlockFfi.BlockQuote(listOf(image, mdParagraph(tail)), byteArrayOf(0, 0))
        val pending = CompletableDeferred<ByteArray>()
        val loads = AtomicInteger()
        val png =
            java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            if (loads.incrementAndGet() == 1) pending.await() else png
        }
        try {
            renderScreen(card = articleCard(), document = mdDoc(quote))
            val text = composeRule.onNodeWithText(tail).assertIsDisplayed()
            val textHeight = text.fetchSemanticsNode().boundsInRoot.height
            assertTrue(textHeight > 0)
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).performClick()
            composeRule.waitUntil(10_000) { loads.get() == 1 }
            assertEquals(
                textHeight,
                text
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot.height,
            )

            pending.complete(byteArrayOf())
            val retryLabel = string(R.string.retry)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                textHeight,
                text
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot.height,
            )
            composeRule.onNodeWithText(retryLabel).performTouchInput { click() }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(photo).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription(photo).assertIsDisplayed()
            assertEquals(
                textHeight,
                text
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot.height,
            )
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** A narrow Markdown cell shows the failure and description while preserving the full Retry action. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun tableImageFailureKeepsTheWholeRetryTarget() {
        val loads = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            loads.incrementAndGet()
            byteArrayOf()
        }
        try {
            val photo = mdImage("https://images.example/table.png", alt = "Table photograph")
            val header = listOf(mdCell("Photograph"), mdCell("First column heading"), mdCell("Second column heading"))
            val table = mdTable(header, listOf(listOf(mdCell(photo), mdCell("A"), mdCell("B"))))
            renderScreen(card = articleCard(), document = mdDoc(table))
            composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).performTouchInput { click() }
            val retryLabel = string(R.string.retry)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(string(R.string.nostr_event_image_failed), substring = true).assertIsDisplayed()
            composeRule.onNodeWithText("Table photograph", substring = true).assertIsDisplayed()
            val retry = composeRule.onNodeWithText(retryLabel).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            assertTrue(retry.fetchSemanticsNode().boundsInRoot.height >= 48f)
            retry.performTouchInput { click() }
            composeRule.waitUntil(10_000) { loads.get() == 2 }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** Long alt text at 200% does not move Retry below a tight table's viewport. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun longTableImageDescriptionKeepsRetryOnScreen() {
        val loads = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            loads.incrementAndGet()
            byteArrayOf()
        }
        try {
            val photo = mdImage("https://images.example/table.png", alt = "Long table image description ".repeat(20))
            val header = listOf(mdCell("Photograph"), mdCell("First column heading"), mdCell("Second column heading"))
            val table = mdTable(header, listOf(listOf(mdCell(photo), mdCell("A"), mdCell("B"))))
            renderScreen(card = articleCard(), document = mdDoc(table), fontScale = 2f)
            val view = string(R.string.nostr_event_view_image)
            composeRule.onNode(hasText(view) or hasContentDescription(view)).performTouchInput { click() }
            val retry = string(R.string.retry)
            val retryMatcher = hasText(retry) or hasContentDescription(retry)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(retryMatcher).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(retryMatcher).assertIsDisplayed().performTouchInput { click() }
            composeRule.waitUntil(10_000) { loads.get() == 2 }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** The same reader block retains the disclosure choice when its callbacks change. */
    @Test
    fun readerDisclosureStaysOpenWhenBlockRecomposes() {
        val block =
            MarkdownBlockFfi.Details(
                summary = listOf(mdText("Reader section")),
                open = false,
                body = listOf(mdParagraph("Reader section content")),
                blankLinesBefore = byteArrayOf(0),
            )
        var displayNameLookup by mutableStateOf<(String) -> String?>({ null })
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderBlock(
                    block = block,
                    mentionDisplayName = displayNameLookup,
                    onNostrProfileTap = {},
                )
            }
        }

        val content = composeRule.onNodeWithText("Reader section content")
        composeRule.onNodeWithText("Reader section").performClick()
        content.assertIsDisplayed()
        composeRule.runOnIdle { displayNameLookup = { "Alex" } }
        content.assertIsDisplayed()
    }

    @Test
    fun parserFailureKeepsTheCompleteBodyInTheReader() {
        val tail = "The complete fallback tail remains available."
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderDialog(
                    card = noteCard().copy(readerBody = "Long fallback text ".repeat(600) + tail),
                    authoredReference = AUTHORED_REFERENCE,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    parseMarkdown = { throw IllegalStateException("Parser unavailable") },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(NOSTR_EVENT_READER_LOADING_TAG).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText(tail, substring = true))
        composeRule.onNodeWithText(tail, substring = true).assertIsDisplayed()
    }

    /** Verifies the note reader keeps full safe content, event context, and independent controls. */
    @Test
    fun noteReaderShowsCompleteMarkdownAndContextWithoutRecursiveCards() {
        var copies = 0
        var externalOpens = 0
        var dismissals = 0
        renderScreen(
            document = readerDocument(),
            author = "Alex Morgan",
            onCopyReference = { copies++ },
            onOpenExternal = { externalOpens++ },
            onDismiss = { dismissals++ },
        )

        composeRule.onNodeWithText(string(R.string.nostr_event_type_note)).assertIsDisplayed()
        composeRule.onNodeWithText("Alex Morgan ·", substring = true).assertIsDisplayed()
        // The reader stands for its event, so the encoded reference is not printed (#3317).
        composeRule.onNodeWithText("nevent1", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("The complete first paragraph is visible.").assertIsDisplayed()
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText(LONG_MIDDLE))
        composeRule.onNodeWithText(LONG_MIDDLE).fetchSemanticsNode()
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(
            hasText("The final paragraph is visible too."),
        )
        composeRule.onNodeWithText("The final paragraph is visible too.").assertIsDisplayed()
        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(hasText("Visit the project page"))
        val linkText = renderedText("Visit the project page")
        assertTrue(linkText.getLinkAnnotations(0, linkText.length).isNotEmpty())

        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToNode(
            hasText("note1qqqqqqq", substring = true),
        )
        composeRule.onNodeWithText("note1qqqqqqq", substring = true).assertIsDisplayed()
        val nestedText = renderedText("note1qqqqqqq", substring = true)
        assertTrue(nestedText.getLinkAnnotations(0, nestedText.length).isEmpty())
        composeRule.onNodeWithTag(NOSTR_NOTE_PREVIEW_ACTION_TAG).assertDoesNotExist()

        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.nostr_event_open)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.close)).performClick()

        assertEquals(1, copies)
        assertEquals(1, externalOpens)
        assertEquals(1, dismissals)
    }

    /** The article reader shows one local-time publication date and no raw address, keeping Copy (#3317). */
    @Test
    fun articleReaderShowsOnePublicationDateAndNoRawAddress() {
        var copies = 0
        val zone = TimeZone.getDefault()
        // Fourteen hours ahead of UTC, so the local publication date is a day after the UTC one.
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
        try {
            renderScreen(
                card =
                    noteCard().copy(
                        kind = NostrEventCardKind.Article,
                        eventKind = 30_023,
                        title = "An article",
                        publishedAt = PUBLISHED_AT,
                    ),
                document = readerDocument(),
                author = "Alex Morgan",
                onCopyReference = { copies++ },
                onOpenExternal = {},
            )

            composeRule.onNodeWithText("Alex Morgan · Sep 14, 2020").assertIsDisplayed()
            composeRule.onNodeWithText("2025", substring = true).assertDoesNotExist()
            composeRule.onNodeWithText("naddr1", substring = true).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(string(R.string.nostr_event_copy)).performClick()
            assertEquals(1, copies)
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun largeBodyCanScrollToItsFinalParagraph() {
        val fullBody = "Long context ".repeat(10_000) + "\nLast event paragraph"
        renderScreen(
            card = noteCard().copy(readerBody = fullBody),
            document = mdDoc(mdParagraph(fullBody.substringBefore("\nLast")), mdParagraph("Last event paragraph")),
        )
        composeRule
            .onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
            .performScrollToNode(hasText("Last event paragraph", substring = true))
        composeRule.onNodeWithText("Last event paragraph").assertIsDisplayed()
    }

    @Test
    fun imageOnlyEventParsesAnEmptyBodyAndKeepsItsMediaControl() {
        renderEmptyReaderDialog(
            noteCard().copy(
                kind = NostrEventCardKind.Generic,
                eventKind = 20,
                readerBody = null,
                summary = null,
                imageUrls = listOf("https://images.example/manual-only"),
            ),
        )
        composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
    }

    @Test
    fun videoOnlyEventParsesAnEmptyBodyAndKeepsItsMediaControl() {
        renderEmptyReaderDialog(
            noteCard().copy(
                kind = NostrEventCardKind.Video,
                eventKind = 21,
                readerBody = null,
                summary = null,
                mediaUrl = "https://media.example/manual-only",
            ),
        )
        composeRule.onNodeWithText(string(R.string.nostr_event_play_video)).assertIsDisplayed()
    }

    @Test
    fun profileMentionsUseTheResolvedUsernameAndKeepTheirInAppLink() {
        renderScreen(
            document = mdParagraphDoc(mdMention("npub1example")),
            mentionDisplayName = { "Alice" },
        )
        val text = renderedText("Alice", substring = true)
        assertTrue(text.text.contains("Alice"))
        assertTrue(text.getLinkAnnotations(0, text.length).isNotEmpty())
    }

    private fun renderScreen(
        document: MarkdownDocumentFfi,
        card: NostrEventCardModel = noteCard(),
        author: String = "Alex",
        mentionDisplayName: (String) -> String? = { null },
        onCopyReference: (() -> Unit)? = null,
        onOpenExternal: (() -> Unit)? = null,
        onDismiss: () -> Unit = {},
        fontScale: Float? = null,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale ?: density.fontScale)) {
                WhiteNoiseTheme {
                    NostrEventReaderScreen(
                        card = card,
                        document = document,
                        parsing = false,
                        authorDisplayName = { author },
                        mentionDisplayName = mentionDisplayName,
                        onNostrProfileTap = {},
                        onCopyReference = onCopyReference,
                        onOpenExternal = onOpenExternal,
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }

    private fun renderedText(
        text: String,
        substring: Boolean = false,
    ): AnnotatedString {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, substring = substring)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
        return layouts.single().layoutInput.text
    }

    private fun renderEmptyReaderDialog(card: NostrEventCardModel) {
        val calls = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderDialog(
                    card = card,
                    authoredReference = AUTHORED_REFERENCE,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    parseMarkdown = { body ->
                        assertEquals("", body)
                        calls.incrementAndGet()
                        mdDoc()
                    },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitUntil(10_000) {
            calls.get() == 1 &&
                composeRule
                    .onAllNodesWithTag(NOSTR_EVENT_READER_LOADING_TAG)
                    .fetchSemanticsNodes()
                    .isEmpty()
        }
    }

    /** Builds the exact kind-1 event shown by the reader fixture. */
    private fun noteCard() =
        NostrEventCardModel(
            kind = NostrEventCardKind.Note,
            eventIdHex = "a".repeat(64),
            authorPubkeyHex = "b".repeat(64),
            createdAt = 1_765_000_000,
            eventKind = 1,
            title = null,
            summary = "The complete first paragraph is visible.",
            readerBody = "The complete reader body",
        )

    /** Uses kind 30023 to exercise the article-specific image placement. */
    private fun articleCard() = noteCard().copy(kind = NostrEventCardKind.Article, eventKind = 30_023)

    /** Builds a parsed body with ordinary text, an active web link, and an inert nested event reference. */
    private fun readerDocument() =
        mdDoc(
            mdParagraph("The complete first paragraph is visible."),
            mdParagraph(mdText("Visit the "), mdLink("https://example.com/project", "project page")),
            mdParagraph(mdNostrUri(NESTED_NOTE)),
            mdParagraph(LONG_MIDDLE),
            mdParagraph("The final paragraph is visible too."),
        )

    private fun bodyImageDocument() =
        mdParagraphDoc(
            mdImage("https://images.example/reader-body", alt = "Photo caption"),
        )

    /** Resolves one localized string through the Robolectric application context. */
    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)

    private companion object {
        const val AUTHORED_REFERENCE = "nevent1qqs8f4r0originalreference6da8fv0"

        // 2020-09-13T23:00:00Z, which is already 2020-09-14 in Kiritimati.
        const val PUBLISHED_AT = 1_600_038_000L
        const val NESTED_NOTE = "note1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqsn9e8p"
        val LONG_MIDDLE = "Long middle context ".repeat(80)
    }
}
