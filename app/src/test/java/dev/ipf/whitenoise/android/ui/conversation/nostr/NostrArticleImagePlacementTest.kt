package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_TABLE_COLUMNS
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdBulletList
import dev.ipf.whitenoise.android.ui.mdCell
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdListItem
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdStrike
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdTable
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h1400dp-mdpi")
class NostrArticleImagePlacementTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The plain-text reader keeps the signed cover even when earlier attachments fill its image slots. */
    @Test
    fun plainTextFallbackReservesRoomForTheSignedCover() {
        val cover = "https://images.example/cover.png"
        val body = "The original article body remains readable."
        val tags =
            List(MAX_READER_IMAGES) { index ->
                listOf("imeta", "url https://images.example/photo-$index.png", "m image/png")
            }
        val quote = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 1) { mdParagraph("Quoted paragraph") }
        val loads = CopyOnWriteArrayList<String>()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            loads += url
            byteArrayOf()
        }
        try {
            renderScreen(
                card = articleWithCover(cover, *tags.toTypedArray()).copy(readerBody = body),
                document = mdDoc(MarkdownBlockFfi.BlockQuote(quote, ByteArray(quote.size))),
            )
            composeRule.onNodeWithText(body).assertIsDisplayed()
            val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
            actions.assertCountEquals(MAX_READER_IMAGES)
            actions[0].performClick()
            composeRule.waitUntil(10_000) { cover in loads }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** A plain-text article without a cover shows each tagged image once. */
    @Test
    fun plainTextFallbackDeduplicatesTaggedImageFragmentsWithoutACover() {
        val image = "https://images.example/photo.png"
        val alias = "$image#photo"
        val card =
            articleWithCover(
                null,
                listOf("imeta", "url $image", "m image/png"),
                listOf("imeta", "url $alias", "m image/png"),
            )
        assertEquals(listOf(image, alias), card.imageUrls)
        val quote = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 1) { mdParagraph("Quoted paragraph") }
        renderScreen(card, mdDoc(MarkdownBlockFfi.BlockQuote(quote, ByteArray(quote.size))))

        composeRule.onNodeWithText(requireNotNull(card.readerBody)).assertIsDisplayed()
        composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(1)
    }

    /** A malformed cover leaves the first valid attachment in the formatted reader. */
    @Test
    @Config(qualifiers = "en-w400dp-h2500dp-mdpi")
    fun formattedArticleKeepsAttachmentsWhenCoverUrlIsTooLong() {
        assertOversizedCoverDoesNotDisplaceAttachments(
            mdDoc(mdParagraph("Article text")),
            expectedPanes = MAX_READER_IMAGES,
        )
    }

    /** An unusable cover consumes none of the eight plain-text gallery slots. */
    @Test
    @Config(qualifiers = "en-w400dp-h2500dp-mdpi")
    fun plainTextFallbackKeepsAllAttachmentsWhenCoverUrlIsTooLong() {
        val quote = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 1) { mdParagraph("Quoted paragraph") }
        val document = mdDoc(MarkdownBlockFfi.BlockQuote(quote, ByteArray(quote.size)))
        assertOversizedCoverDoesNotDisplaceAttachments(document, expectedPanes = MAX_READER_IMAGES)
    }

    /** Checks what the real gallery requests after one tap with every pane in view. */
    private fun assertOversizedCoverDoesNotDisplaceAttachments(
        document: MarkdownDocumentFfi,
        expectedPanes: Int,
    ) {
        val cover = "https://images.example/${"a".repeat(2048)}.png"
        val attachments = List(MAX_READER_IMAGES) { "https://images.example/attachment-$it.png" }
        val tags = attachments.map { listOf("imeta", "url $it", "m image/png") }
        val card = articleWithCover(cover, *tags.toTypedArray())
        assertEquals(attachments, card.imageUrls)
        val loads = CopyOnWriteArrayList<String>()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            loads += url
            byteArrayOf()
        }
        try {
            renderScreen(card, document)
            val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
            actions.assertCountEquals(expectedPanes)
            actions[0].performClick()
            composeRule.waitUntil(10_000) { loads.size >= expectedPanes }
            assertEquals(attachments.take(expectedPanes).toSet(), loads.toSet())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** The cover's authored fragment link keeps its inline place even when earlier attachments fill the list. */
    @Test
    fun extensionlessCoverWithFragmentRendersAtItsLinkWhenAttachmentSlotsAreFull() {
        val cover = "https://images.example/photos/cover"
        val tags =
            List(MAX_READER_IMAGES) { index ->
                listOf("imeta", "url https://images.example/photo-$index.png", "m image/png")
            }
        val card = articleWithCover(cover, *tags.toTypedArray())
        assertEquals(MAX_READER_IMAGES, card.imageUrls.size)
        assertTrue(cover !in card.imageUrls)
        val bodyCover = "$cover#photo"
        renderScreen(card, mdDoc(mdParagraph("Before the cover"), mdParagraph(mdLink(bodyCover, bodyCover))))

        val panes =
            composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(MAX_READER_IMAGES)
        val before = composeRule.onNodeWithText("Before the cover").fetchSemanticsNode().boundsInRoot
        assertTrue(before.bottom <= panes[0].fetchSemanticsNode().boundsInRoot.top)
        composeRule.onAllNodesWithText(bodyCover).assertCountEquals(0)
    }

    /** A root cover appears once at its authored slash-form destination. */
    @Test
    fun rootCoverWithSlashRendersOnlyAtItsAuthoredPosition() {
        val root = "https://images.example"
        val lead = "The cover follows"
        renderScreen(articleWithCover(root), mdDoc(mdParagraph(lead), mdParagraph(mdImage("$root/"))))

        val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(1)
        val before = composeRule.onNodeWithText(lead).fetchSemanticsNode().boundsInRoot
        assertTrue(before.bottom <= panes[0].fetchSemanticsNode().boundsInRoot.top)
    }

    /** Long articles keep inline images within the shared node budget. */
    @Test
    fun articleFindsImageBeyondTheNestedSiblingLimit() {
        val url = "https://images.example/last-photo.png"
        val filler = List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdParagraph("Paragraph $it") }
        val tail = List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdText(" ") } + mdImage(url)
        renderScreen(articleWithCover(null), mdDoc(filler + mdParagraph(tail)))

        composeRule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG).performScrollToIndex(filler.size + 1)
        composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        composeRule.onNodeWithText(url).assertDoesNotExist()
    }

    /** Tagged photos follow the article when there is no explicit cover. */
    @Test
    fun unlinkedTaggedImagesFollowTheArticleWithoutACover() {
        val tags = List(2) { listOf("imeta", "url https://images.example/tag-$it.png", "m image/png") }
        val card = articleWithCover(null, *tags.toTypedArray())
        renderScreen(card, mdDoc(mdParagraph("Article text"), mdParagraph("Closing paragraph")))

        val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(2)
        val closing = composeRule.onNodeWithText("Closing paragraph").fetchSemanticsNode().boundsInRoot
        assertTrue(closing.bottom <= panes[0].fetchSemanticsNode().boundsInRoot.top)
    }

    /** The signed cover takes precedence when an attachment appears earlier in the event tags. */
    @Test
    fun signedCoverWinsOverAnEarlierImageAttachment() {
        val cover = "https://images.example/cover.png"
        val attachment = "https://images.example/attachment.png"
        val loads = CopyOnWriteArrayList<String>()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            loads += url
            byteArrayOf()
        }
        try {
            renderScreen(
                card =
                    articleWithCover(
                        cover,
                        listOf("imeta", "url $attachment", "m image/png"),
                    ),
                document = mdDoc(mdParagraph("Start of article")),
            )
            val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(2)
            val text = composeRule.onNodeWithText("Start of article").fetchSemanticsNode().boundsInRoot
            assertTrue(panes[0].fetchSemanticsNode().boundsInRoot.bottom <= text.top)
            assertTrue(text.bottom <= panes[1].fetchSemanticsNode().boundsInRoot.top)
            panes[0].performClick()
            composeRule.waitUntil(10_000) { loads.size == 2 }
            assertEquals(setOf(cover, attachment), loads.toSet())
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** A signed cover keeps its authored position even after the eight regular slots fill. */
    @Test
    fun lateSignedCoverStaysAtItsFirstAuthoredLink() {
        val cover = "https://images.example/photos/cover"
        val pictures = List(MAX_READER_IMAGES) { mdParagraph(mdImage("https://images.example/photo-$it.png")) }
        val blocks = listOf(mdParagraph("Article start")) + pictures + mdParagraph("Cover follows")
        renderScreen(articleWithCover(cover), mdDoc(blocks + mdParagraph(mdAutolink(cover))))

        val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        panes.assertCountEquals(MAX_READER_IMAGES)
        val start = composeRule.onNodeWithText("Article start").fetchSemanticsNode().boundsInRoot
        val beforeCover = composeRule.onNodeWithText("Cover follows").fetchSemanticsNode().boundsInRoot
        assertTrue(start.bottom <= panes[0].fetchSemanticsNode().boundsInRoot.top)
        assertTrue(beforeCover.bottom <= panes[MAX_READER_IMAGES - 1].fetchSemanticsNode().boundsInRoot.top)
        composeRule.onAllNodesWithText(cover).assertCountEquals(0)
    }

    /** At the table column limit, both image actions still have a visible control to tap. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun narrowTableKeepsImageAndRetryControlsVisible() {
        val loads = AtomicInteger()
        AvatarImageLoader.attachProfileImageFetcher { _, _ ->
            loads.incrementAndGet()
            byteArrayOf()
        }
        try {
            val header = List(MARKDOWN_MAX_TABLE_COLUMNS) { mdCell("Heading") }
            val cells = listOf(mdCell(mdImage("https://images.example/table.png"))) + header.drop(1)
            renderScreen(articleWithCover("invalid cover"), mdDoc(mdTable(header, listOf(cells))))

            val view = string(R.string.nostr_event_view_image)
            composeRule.onNodeWithContentDescription(view).assertIsDisplayed().performTouchInput { click() }
            val retry = string(R.string.retry)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription(retry).assertIsDisplayed().performTouchInput { click() }
            composeRule.waitUntil(10_000) { loads.get() == 2 }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    @Test
    fun taggedExtensionlessImagesRenderAtTheirLinks() {
        val first = "https://images.example/photos/first"
        val second = "https://images.example/photos/second"
        val card =
            articleWithCover(
                "https://images.example/cover.png",
                listOf("imeta", "url $first", "m image/png"),
                listOf("imeta", "url $second", "m image/jpeg"),
            )
        renderScreen(
            card,
            mdDoc(
                mdParagraph("Before the illustrations"),
                mdParagraph(mdAutolink(first)),
                mdParagraph(mdLink(second, second)),
                mdParagraph(mdLink(first, "Open the first photograph")),
            ),
        )

        val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        actions.assertCountEquals(3)
        val before = composeRule.onNodeWithText("Before the illustrations").fetchSemanticsNode().boundsInRoot
        val after = composeRule.onNodeWithText("Open the first photograph").fetchSemanticsNode().boundsInRoot
        assertTrue(before.bottom <= actions[1].fetchSemanticsNode().boundsInRoot.top)
        assertTrue(actions[2].fetchSemanticsNode().boundsInRoot.bottom <= after.top)
    }

    /** Repeated non-cover illustrations keep their places and each consumes an inline slot. */
    @Test
    fun repeatedBodyIllustrationsCountAsSeparateInlineImages() {
        val url = "https://images.example/illustration.png"
        val paragraphs = List(MAX_READER_IMAGES) { mdParagraph(mdText("Illustration ${it + 1}"), mdImage(url)) }
        renderScreen(
            card = articleWithCover("https://images.example/cover.png"),
            document = mdDoc(paragraphs + mdParagraph(mdAutolink(url))),
        )
        val actions = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        actions.assertCountEquals(MAX_READER_IMAGES + 1)
        val firstText = composeRule.onNodeWithText("Illustration 1").fetchSemanticsNode().boundsInRoot
        val secondText = composeRule.onNodeWithText("Illustration 2").fetchSemanticsNode().boundsInRoot
        val firstImage = actions[1].fetchSemanticsNode().boundsInRoot
        val secondImage = actions[2].fetchSemanticsNode().boundsInRoot
        assertTrue(firstText.bottom <= firstImage.top && firstImage.bottom <= secondText.top)
        assertTrue(secondText.bottom <= secondImage.top)
        composeRule.onNodeWithText(url).assertIsDisplayed()
    }

    /** A space between pictures leaves no row, even inside a style or a labelled link. */
    @Test
    fun whitespaceBetweenArticleImagesDoesNotRenderATextRow() {
        val first = mdImage("https://images.example/first.png")
        val second = mdImage("https://images.example/second.png")
        val styled = mdStrong(first, mdEmph(mdStrike(" ")), second)
        val linked = mdLink("https://example.com/gallery", listOf(first, mdText(" "), second, mdText("Gallery")))
        renderScreen(
            articleWithCover("https://images.example/cover.png"),
            mdDoc(mdParagraph(styled), mdParagraph(linked)),
        )

        val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        panes.assertCountEquals(5)
        listOf(1, 3).forEach { index ->
            val firstBounds = panes[index].fetchSemanticsNode().boundsInRoot
            val secondBounds = panes[index + 1].fetchSemanticsNode().boundsInRoot
            assertEquals(firstBounds.bottom, secondBounds.top, 1f)
        }
        composeRule.onNodeWithText("Gallery").assertIsDisplayed()
    }

    /** Pictures stay inside list items in order, and a collapsed disclosure hides its picture. */
    @Test
    fun listAndDisclosureImagesStayWithTheirText() {
        val list =
            mdBulletList(
                mdListItem(
                    mdParagraph(
                        mdText("List before"),
                        mdImage("https://images.example/list.png"),
                        mdText("List after"),
                    ),
                ),
            )
        val disclosure =
            MarkdownBlockFfi.Details(
                summary = listOf(mdText("More pictures")),
                open = false,
                body =
                    listOf(
                        mdParagraph(
                            mdText("Details before"),
                            mdImage("https://images.example/details.png"),
                            mdText("Details after"),
                        ),
                    ),
                blankLinesBefore = byteArrayOf(),
            )
        renderScreen(articleWithCover("https://images.example/cover.png"), mdDoc(list, disclosure))

        val panes = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))
        panes.assertCountEquals(2)
        val listImage = panes[1].fetchSemanticsNode().boundsInRoot
        val listBefore = composeRule.onNodeWithText("List before").fetchSemanticsNode().boundsInRoot
        val listAfter = composeRule.onNodeWithText("List after").fetchSemanticsNode().boundsInRoot
        assertTrue(listBefore.bottom <= listImage.top && listImage.bottom <= listAfter.top)

        composeRule.onNodeWithText("More pictures").performClick()
        panes.assertCountEquals(3)
        val detailsImage = panes[2].fetchSemanticsNode().boundsInRoot
        val detailsBefore = composeRule.onNodeWithText("Details before").fetchSemanticsNode().boundsInRoot
        val detailsAfter = composeRule.onNodeWithText("Details after").fetchSemanticsNode().boundsInRoot
        assertTrue(detailsBefore.bottom <= detailsImage.top && detailsImage.bottom <= detailsAfter.top)
    }

    /** An image linked to itself presents one action while a separate destination keeps its label. */
    @Test
    fun selfLinkedImageDoesNotRepeatItsUrl() {
        val image = "https://images.example:443/self.png"
        val normalized = "https://images.example/self.png"
        val page = "https://example.com/photo"
        val label = "Open source page"
        renderScreen(
            articleWithCover(null),
            mdDoc(
                mdParagraph(
                    mdLink(image, listOf(mdImage(image)))
                        .copy(
                            verdict =
                                MarkdownLinkVerdictFfi.External(
                                    normalized,
                                    null,
                                    listOf(MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL),
                                ),
                        ),
                ),
                mdParagraph(mdLink(page, listOf(mdImage("https://images.example/other.png", alt = label)))),
            ),
        )

        composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image)).assertCountEquals(2)
        composeRule.onNodeWithText(image).assertDoesNotExist()
        composeRule.onNodeWithText(normalized).assertDoesNotExist()
        composeRule.onNodeWithText(label).assertIsDisplayed()
    }

    /** The signed cover follows its named link and the link still asks for confirmation. */
    @Test
    fun labeledCoverAppearsBelowItsLinkInTheArticle() {
        val url = "https://images.example/cover.png"
        val label = "Cover photo"
        val link =
            mdLink(url, label).copy(
                verdict =
                    MarkdownLinkVerdictFfi.External(
                        url,
                        null,
                        listOf(MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL),
                    ),
            )
        renderScreen(
            articleWithCover(url),
            mdDoc(mdParagraph("Before the cover"), mdParagraph(link), mdParagraph("After the cover")),
        )

        val pane = composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        val authoredLink = composeRule.onNodeWithText(label).assertIsDisplayed()
        val bounds = pane.fetchSemanticsNode().boundsInRoot
        assertTrue(authoredLink.fetchSemanticsNode().boundsInRoot.bottom <= bounds.top)
        val afterCover = composeRule.onNodeWithText("After the cover").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.bottom <= afterCover.top)
        authoredLink.performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).assertIsDisplayed()
    }

    @Test
    fun namedTaggedPhotoAppearsAfterItsLabelAndBeforeTheNextParagraph() {
        val url = "https://images.example/photos/northern-lights"
        val label = "Northern lights"
        renderScreen(
            articleWithCover(null, listOf("imeta", "url $url", "m image/jpeg")),
            mdDoc(mdParagraph(mdLink(url, label)), mdParagraph("The next morning")),
        )

        val link = composeRule.onNodeWithText(label).assertIsDisplayed()
        val pane = composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        val following = composeRule.onNodeWithText("The next morning").fetchSemanticsNode().boundsInRoot
        assertTrue(link.fetchSemanticsNode().boundsInRoot.bottom <= pane.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.bottom <= following.top)
        link.performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).assertIsDisplayed()
    }

    @Test
    fun explicitCoverAppearsAtTheEmbedWhenANamedLinkPrecedesIt() {
        val url = "https://images.example/cover.png"
        val label = "Open the cover photo"
        renderScreen(
            articleWithCover(url),
            mdDoc(
                mdParagraph(mdLink(url, label)),
                mdParagraph("The cover follows"),
                mdParagraph(mdImage(url, alt = "Clouds on the ridge")),
                mdParagraph("After the cover"),
            ),
        )

        val pane = composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        val preceding = composeRule.onNodeWithText("The cover follows").fetchSemanticsNode().boundsInRoot
        val following = composeRule.onNodeWithText("After the cover").fetchSemanticsNode().boundsInRoot
        assertTrue(preceding.bottom <= pane.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.bottom <= following.top)
        composeRule.onNodeWithText(label).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).assertIsDisplayed()
    }

    @Test
    fun selfLinkedImageKeepsItsHostWarningAction() {
        val url = "https://xn--bcher-kva.example/photo.png"
        val label = "View the source photo"
        val link =
            mdLink(url, listOf(mdImage(url, alt = label))).copy(
                verdict =
                    MarkdownLinkVerdictFfi.External(
                        url,
                        null,
                        listOf(MarkdownLinkConfirmationReasonFfi.INTERNATIONALIZED_HOST),
                    ),
            )
        renderScreen(articleWithCover(null), mdDoc(mdParagraph(link)))

        composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertIsDisplayed()
        composeRule.onNodeWithText(label).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_reason_international)).assertIsDisplayed()
    }

    /** A paragraph link keeps its authored label and confirmation around the image. */
    @Test
    fun paragraphLinkDoesNotRepeatItsImageAltAsAnExtraLabel() {
        val cover = "https://images.example/cover.png"
        val before = "Text before"
        val after = "Text after"
        val alt = "Image description"
        val image = mdStrong(mdImage("https://images.example/linked.png", alt = alt))
        val link = mdLink(cover, listOf(mdText(before), image, mdText(after)))
        renderScreen(articleWithCover(cover), mdDoc(mdParagraph(link)))

        composeRule.onNodeWithText(alt).assertDoesNotExist()
        val opening = composeRule.onNodeWithText(before)
        val closing = composeRule.onNodeWithText(after)
        val pane = composeRule.onAllNodesWithText(string(R.string.nostr_event_view_image))[1]
        assertTrue(opening.fetchSemanticsNode().boundsInRoot.bottom <= pane.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.bottom <= closing.fetchSemanticsNode().boundsInRoot.top)
        closing.performTouchInput { click(Offset(10f, center.y)) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).assertIsDisplayed()
    }

    private fun renderScreen(
        card: NostrEventCardModel,
        document: MarkdownDocumentFfi,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document = document,
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                )
            }
        }
    }

    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)
}

/** Maps the original event tags exactly as a resolved article does. */
internal fun articleWithCover(
    cover: String?,
    vararg earlierTags: List<String>,
): NostrEventCardModel =
    NostrEvent(
        id = "a".repeat(64),
        pubkey = "b".repeat(64),
        createdAt = 1,
        kind = 30_023,
        tags = earlierTags.toList() + listOfNotNull(cover?.let { listOf("image", it) }),
        content = "The article",
        sig = "0".repeat(128),
    ).toCardModel()
