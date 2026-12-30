package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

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
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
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

    /** A paragraph link keeps its authored label and confirmation around the image. */
    @Test
    fun paragraphLinkDoesNotRepeatItsImageAltAsAnExtraLabel() {
        val before = "Text before"
        val after = "Text after"
        val alt = "Image description"
        val image = mdStrong(mdImage("https://images.example/linked.png", alt = alt))
        val link = mdLink("https://example.com/destination", listOf(mdText(before), image, mdText(after)))
        renderScreen(articleWithCover("https://images.example/cover.png"), mdDoc(mdParagraph(link)))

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
    cover: String,
    vararg earlierTags: List<String>,
): NostrEventCardModel =
    NostrEvent(
        id = "a".repeat(64),
        pubkey = "b".repeat(64),
        createdAt = 1,
        kind = 30_023,
        tags = earlierTags.toList() + listOf(listOf("image", cover)),
        content = "The article",
        sig = "0".repeat(128),
    ).toCardModel()
