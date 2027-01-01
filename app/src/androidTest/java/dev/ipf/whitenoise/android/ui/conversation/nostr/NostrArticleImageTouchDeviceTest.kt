package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.core.NostrEventReferenceOccurrence
import dev.ipf.whitenoise.android.ui.conversation.media.MEDIA_VIEWER_PAGE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises the article's touch targets using an isolated card cache and local image bytes. */
@RunWith(AndroidJUnit4::class)
class NostrArticleImageTouchDeviceTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** Opens the reader from its card and loads both inline images after one touch. */
    @Test
    fun cardTapOpensArticleAndOneImageRequestLoadsBothInlinePhotos() {
        val card =
            NostrEventCardModel(
                kind = NostrEventCardKind.Article,
                eventIdHex = "a".repeat(64),
                authorPubkeyHex = "b".repeat(64),
                createdAt = 1_700_000_000,
                eventKind = 30_023,
                title = "An evening on the coast",
                summary = "Two photographs from the walk",
                readerBody = "The original article",
            )
        val reference = NostrEventReferenceOccurrence(NostrEventReference.Event(card.eventIdHex), card.eventIdHex)
        val first = Photo("The walk begins", "Path above the sea", "https://images.example/device-path.png")
        val second = Photo("The light fades", "Evening at the harbor", "https://images.example/device-harbor.png")
        val document = MarkdownDocumentFfi(listOf(first.block(), second.block()), false, byteArrayOf())
        val loads = CopyOnWriteArrayList<String>()
        val pixels = sampleImage()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            loads.add(url)
            pixels
        }
        try {
            NostrEventCardResolver(
                parentScope = CoroutineScope(Dispatchers.Main.immediate),
                readCached = { references -> references.map { NostrEventCardState.Loaded(card) } },
                refresh = { error("The device fixture uses the cached article") },
            ).use { resolver ->
                rule.setContent {
                    WhiteNoiseTheme {
                        NostrEventCards(
                            references = listOf(reference),
                            resolver = resolver,
                            authorDisplayName = { "Article author" },
                            mentionDisplayName = { null },
                            onNostrProfileTap = {},
                            parseMarkdown = { document },
                            contentColor = Color.Black,
                        )
                    }
                }
                checkArticle(requireNotNull(card.title), first, second, loads)
            }
        } finally {
            AvatarImageLoader.clear()
            AvatarImageLoader.resetProfileImageFetcherForTests()
        }
    }

    /** Touches the card, the one load action and the second loaded image on the device. */
    private fun checkArticle(
        title: String,
        first: Photo,
        second: Photo,
        loads: List<String>,
    ) {
        val cardTitle = hasText(title) and hasAnyAncestor(hasTestTag(NOSTR_EVENT_CARD_BOUNDS_TAG))
        rule.waitUntil(10_000) { rule.onAllNodes(cardTitle, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(cardTitle, useUnmergedTree = true).performTouchInput { click() }

        val reader = rule.onNodeWithTag(NOSTR_EVENT_READER_BODY_TAG)
        val inReader = hasAnyAncestor(hasTestTag(NOSTR_EVENT_READER_BODY_TAG))
        val viewLabel = rule.activity.getString(R.string.nostr_event_view_image)
        val firstAction = hasText(viewLabel) and inReader
        rule.waitUntil(10_000) { rule.onAllNodes(firstAction).fetchSemanticsNodes().isNotEmpty() }
        val panel = rule.onAllNodes(firstAction)[0].assertIsDisplayed()
        val firstCaption = rule.onNode(hasText(first.caption) and inReader).fetchSemanticsNode().boundsInRoot
        assertTrue(firstCaption.bottom <= panel.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(loads.isEmpty())
        panel.performTouchInput { click() }
        rule.waitUntil(10_000) { first.url in loads }

        val secondDescription = hasContentDescription(second.alt) and inReader
        val secondImage = secondDescription and hasClickAction()
        reader.performScrollToNode(secondDescription)
        rule.waitUntil(10_000) { rule.onAllNodes(secondImage).fetchSemanticsNodes().isNotEmpty() }
        val target = rule.onNode(secondImage).assertIsDisplayed()
        val secondCaption = rule.onNode(hasText(second.caption) and inReader).fetchSemanticsNode().boundsInRoot
        assertTrue(secondCaption.bottom <= target.fetchSemanticsNode().boundsInRoot.top)
        target.performTouchInput { click() }
        rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).assertIsDisplayed()
        pressBack()
        reader.assertIsDisplayed()
        assertEquals(mapOf(first.url to 1, second.url to 1), loads.groupingBy { it }.eachCount())
    }

    /** Supplies a PNG without credentials, network or filesystem fixtures. */
    private fun sampleImage(): ByteArray =
        ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.CYAN)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            bitmap.recycle()
            output.toByteArray()
        }

    private data class Photo(
        val caption: String,
        val alt: String,
        val url: String,
    ) {
        /** Keeps each illustrated paragraph anchored to its own Markdown image node. */
        fun block(): MarkdownBlockFfi =
            MarkdownBlockFfi.Paragraph(
                listOf(
                    MarkdownInlineFfi.Text(caption),
                    MarkdownInlineFfi.Image(
                        dest = url,
                        title = null,
                        alt = listOf(MarkdownInlineFfi.Text(alt)),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
    }
}
