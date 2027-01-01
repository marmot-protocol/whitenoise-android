package dev.ipf.whitenoise.android.ui.conversation.nostr

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h1000dp-mdpi")
class NostrEventMediaLinkTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun ordinaryNoteImageAutolinkOpensTheImageActionOnlyAfterTap() {
        val url = "https://cdn.example/photo.jpg"
        val opened = mutableListOf<String>()
        render(autolinkFixture(url, MarkdownAutolinkKindFfi.URI, MarkdownLinkDestinationKindFfi.WEB), opened)
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        composeRule.onNodeWithText(url).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.runOnIdle { assertEquals(listOf("image:$url"), opened) }
    }

    /** Checks that a misleading video label requires confirmation before in-app playback. */
    @Test
    fun labelledNoteVideoLinkRetainsConfirmationThenOpensTheVideoAction() {
        val url = "https://cdn.example/clip.mp4"
        val opened = mutableListOf<String>()
        render(
            linkFixture(
                dest = url,
                title = null,
                children = listOf(MarkdownInlineFfi.Text("another-video.example")),
                classification = MarkdownLinkDestinationKindFfi.WEB,
            ),
            opened,
        )
        composeRule.onNodeWithText("another-video.example").performTouchInput { click(Offset(10f, center.y)) }
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        val label = string(R.string.link_confirm_open)
        composeRule.onNodeWithText(label).performClick()
        composeRule.runOnIdle { assertEquals(listOf("video:$url"), opened) }
    }

    /** A note's misleading image label still requires confirmation. */
    @Test
    fun labelledNoteImageLinkOpensTheImageActionOnlyAfterConfirmation() {
        val url = "https://cdn.example/photo.jpg"
        val label = "another-image.example"
        val opened = mutableListOf<String>()
        val inline = linkFixture(url, null, listOf(MarkdownInlineFfi.Text(label)), MarkdownLinkDestinationKindFfi.WEB)
        render(inline, opened)

        composeRule.onNodeWithText(label).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        val confirm = string(R.string.link_confirm_open)
        composeRule.onNodeWithText(confirm).performClick()
        composeRule.runOnIdle { assertEquals(listOf("image:$url"), opened) }
    }

    /** Checks that the note gallery excludes the selected video even when it uses image syntax. */
    @Test
    fun noteMarkdownImageWithVideoMetadataOpensThePlayer() {
        val opened = mutableListOf<String>()
        render(mdImage(VIDEO_BODY_URL, VIDEO_LABEL), opened, typedVideoCard(kind = 1))

        composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.nostr_event_play_video)).assertIsDisplayed()
        composeRule.onNodeWithText(VIDEO_LABEL).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        composeRule.runOnIdle { assertEquals(listOf("video:$VIDEO_URL"), opened) }
    }

    /** Opens the selected video with its explicit HTTPS port after confirmation. */
    @Test
    fun preparedArticleKeepsSelectedVideoOutOfCoverAndInlineImages() {
        val opened = mutableListOf<String>()
        val fragmentLink = "$VIDEO_BODY_URL#t=10"
        val card = typedVideoCard(kind = 30_023, videoUrl = VIDEO_PORT_URL, imageUrl = fragmentLink)
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(listOf(mdLink(VIDEO_BODY_URL, VIDEO_BODY_URL))),
                    MarkdownBlockFfi.Paragraph(listOf(mdImage(VIDEO_BODY_URL, VIDEO_LABEL))),
                    MarkdownBlockFfi.Paragraph(listOf(mdAutolink(fragmentLink))),
                ),
                false,
                byteArrayOf(),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                val prepared = rememberNostrReaderPreparation(card, { document })
                NostrEventReaderScreen(
                    card = card,
                    document = prepared.document,
                    parsing = prepared.parsing,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                    onViewImage = { opened += "image:$it" },
                    onPlayVideo = { opened += "video:$it" },
                    preparation = prepared,
                )
            }
        }

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag(NOSTR_EVENT_READER_LOADING_TAG).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText(string(R.string.nostr_event_play_video)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.nostr_event_view_image)).assertDoesNotExist()
        composeRule.onNodeWithText(fragmentLink).assertIsDisplayed()
        composeRule.onNodeWithText(VIDEO_LABEL).performTouchInput { click(Offset(10f, center.y)) }
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }
        composeRule.onNodeWithText(string(R.string.link_confirm_open)).performClick()
        composeRule.runOnIdle { assertEquals(listOf("video:$VIDEO_PORT_URL"), opened) }
    }

    /** Gives an extensionless typed video an overlapping image tag. */
    private fun typedVideoCard(
        kind: Int,
        videoUrl: String = VIDEO_URL,
        imageUrl: String = VIDEO_BODY_URL,
    ) = NostrEvent(
        id = "a".repeat(64),
        pubkey = "b".repeat(64),
        createdAt = 1,
        kind = kind,
        tags = listOf(listOf("imeta", "url $videoUrl", "m video/mp4"), listOf("image", imageUrl)),
        content = "![$VIDEO_LABEL]($VIDEO_BODY_URL)",
        sig = "c".repeat(128),
    ).toCardModel()

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private fun noteCard() =
        NostrEventCardModel(
            kind = NostrEventCardKind.Note,
            eventIdHex = "a".repeat(64),
            authorPubkeyHex = "b".repeat(64),
            createdAt = 1,
            eventKind = 1,
            title = null,
            summary = "Note",
            readerBody = "Note",
        )

    private fun render(
        inline: MarkdownInlineFfi,
        opened: MutableList<String>,
        card: NostrEventCardModel = noteCard(),
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                NostrEventReaderScreen(
                    card = card,
                    document =
                        MarkdownDocumentFfi(
                            listOf(MarkdownBlockFfi.Paragraph(listOf(inline))),
                            false,
                            byteArrayOf(),
                        ),
                    parsing = false,
                    authorDisplayName = { "Alex" },
                    mentionDisplayName = { null },
                    onNostrProfileTap = {},
                    onDismiss = {},
                    onViewImage = { opened += "image:$it" },
                    onPlayVideo = { opened += "video:$it" },
                )
            }
        }
    }

    private companion object {
        const val VIDEO_URL = "https://cdn.example/opaque-video"
        const val VIDEO_PORT_URL = "https://cdn.example:443/opaque-video"
        const val VIDEO_BODY_URL = "https://CDN.example/opaque-video"
        const val VIDEO_LABEL = "Clip"
    }
}
