package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.chats.ChatRowPreviewLine
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPROFILE
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdNostrUri
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.rememberMarkdownPreviewText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The same native profile references remain readable on both bubble surfaces and inert row previews. */
@Config(qualifiers = "en-w400dp-h1000dp-mdpi")
class ProfileReferenceScreenshotTest : ShotsComposeV2Test() {
    /** Incoming, outgoing and preview profile labels in the light palette. */
    @Test fun profileReferencesLight() = capture("profile_references_light.png", dark = false)

    /** The same content and fallback on the dark palette. */
    @Test fun profileReferencesDark() = capture("profile_references_dark.png", dark = true)

    /** RTL layout, AMOLED and 200 percent text retain identity and readable wrapping. */
    @Test fun profileReferencesAmoledLargeRtl() {
        capture("profile_references_amoled_large_rtl.png", dark = true, amoled = true, largeRtl = true)
    }

    /** The attachment marker and resolved profile caption share the row's one visible paragraph. */
    @Test fun photoCaptionWithProfileReferenceStaysOnTheVisibleLine() = capturePhotoCaption()

    /** Large RTL surroundings preserve one readable caption and its native placeholder. */
    @Test fun photoCaptionWithProfileReferenceStaysOnTheVisibleLineLargeRtl() = capturePhotoCaption(largeRtl = true)

    /** Emoji-only and shortcode mention names render artwork in bubbles and previews. */
    @Test fun emojiMentionNamesLight() {
        captureEmojiMentions("profile_references_emoji_mentions_light.png", dark = false)
    }

    /** Emoji-only mention names stay crisp in AMOLED dark RTL at 200% font scale. */
    @Test fun emojiMentionNamesAmoledLargeRtl() {
        captureEmojiMentions(
            "profile_references_emoji_mentions_amoled_large_rtl.png",
            dark = true,
            amoled = true,
            largeRtl = true,
        )
    }

    private fun captureEmojiMentions(
        file: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val doc =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("Hey "),
                            MarkdownInlineFfi.NostrMention(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
                            ),
                            MarkdownInlineFfi.Text(" and "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                            ),
                            MarkdownInlineFfi.Text("!"),
                        ),
                    ),
                ),
                false,
                byteArrayOf(),
            )
        val names: (String) -> String? = { if (it == MEMBER_NPUB) ":marmot:" else "Ada :marmot_wave: :unknown:" }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f) {
                val layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                    Surface(modifier = Modifier.width(400.dp).testTag("profile-emoji-mentions")) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            val incoming = messageBubblePresentation(deleted = false, mine = false)
                            Surface(
                                color = colorFromArgb(incoming.backgroundArgb),
                                contentColor = colorFromArgb(incoming.contentArgb),
                            ) {
                                MarkdownMessageBody(doc, modifier = Modifier.padding(12.dp), mentionDisplayName = names)
                            }
                            ChatRowPreviewLine(
                                preview =
                                    rememberMarkdownPreviewText(
                                        doc,
                                        applyProfileDirection = false,
                                        mentionDisplayName = names,
                                    ),
                                fontStyle = FontStyle.Normal,
                                attachmentKind = null,
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("profile-emoji-mentions").captureRoboImage("src/test/snapshots/$file")
    }

    /** Measures the production preview; records the default layout once the caption is on its first line. */
    private fun capturePhotoCaption(largeRtl: Boolean = false) {
        val document = mdParagraphDoc(mdText("hi "), mdNostrUri(MEMBER_NPROFILE, MarkdownNostrHrpFfi.NPROFILE))
        composeRule.setThemedSurface(
            look = ShotsLook(fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl),
            modifier = Modifier.width(300.dp).testTag("photo-caption"),
        ) {
            ChatRowPreviewLine(
                preview = rememberMarkdownPreviewText(document, applyProfileDirection = false) { "Alice" },
                fontStyle = FontStyle.Normal,
                attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                modifier = Modifier.testTag("photo-caption-text"),
            )
        }
        composeRule.waitForIdle()
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithTag("photo-caption-text").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(1, layout.lineCount)
        val captionText = layout.layoutInput.text.text
        val captionEnd = captionText.indexOf("hi @Alice") + "hi @Alice".length
        assertTrue("The native caption must exist in the composed text", captionEnd >= "hi @Alice".length)
        assertTrue(
            "The caption must be on the visible first line",
            layout.getLineEnd(0, visibleEnd = true) >= captionEnd,
        )
        if (!largeRtl) {
            composeRule
                .onNodeWithTag("photo-caption")
                .captureRoboImage("src/test/snapshots/profile_photo_caption_light.png")
        }
    }

    private fun capture(
        file: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val resolved = document()
        composeRule.setThemedSurface(
            look = ShotsLook(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl),
            modifier = Modifier.width(400.dp).testTag("profile-references"),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                ProfileBubble(resolved, mine = false)
                ProfileBubble(resolved, mine = true)
                ChatRowPreviewLine(
                    preview = rememberMarkdownPreviewText(resolved, applyProfileDirection = false) { "Alice" },
                    fontStyle = FontStyle.Normal,
                    attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                )
                MarkdownMessageBody(document = resolved, mentionDisplayName = { null })
            }
        }
        composeRule.onNodeWithTag("profile-references").captureRoboImage("src/test/snapshots/$file")
    }

    @Composable
    private fun ProfileBubble(
        document: MarkdownDocumentFfi,
        mine: Boolean,
    ) {
        val presentation = messageBubblePresentation(deleted = false, mine = mine)
        Surface(
            color = colorFromArgb(presentation.backgroundArgb),
            contentColor = colorFromArgb(presentation.contentArgb),
        ) {
            MarkdownMessageBody(
                document,
                modifier = Modifier.padding(12.dp),
                mentionDisplayName = { "Alice" },
            )
        }
    }

    private fun document(): MarkdownDocumentFfi =
        mdParagraphDoc(
            mdMention(MEMBER_NPUB),
            mdText(" · "),
            mdNostrUri(MEMBER_NPROFILE, MarkdownNostrHrpFfi.NPROFILE),
        )
}
