package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.chats.ChatRowPreviewLine
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPROFILE
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.rememberMarkdownPreviewText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The same native profile references remain readable on both bubble surfaces and inert row previews. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w400dp-h1000dp-mdpi")
class ProfileReferenceScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Incoming, outgoing and preview profile labels in the light palette. */
    @Test
    fun profileReferencesLight() = capture("profile_references_light.png", dark = false)

    /** The same content and fallback on the dark palette. */
    @Test
    fun profileReferencesDark() = capture("profile_references_dark.png", dark = true)

    /** The attachment marker and resolved profile caption share the row's one visible paragraph. */
    @Test
    fun photoCaptionWithProfileReferenceStaysOnTheVisibleLine() {
        capturePhotoCaption()
    }

    /** Large RTL surroundings preserve one readable caption and its native placeholder. */
    @Test
    fun photoCaptionWithProfileReferenceStaysOnTheVisibleLineLargeRtl() {
        capturePhotoCaption(largeRtl = true)
    }

    /** Measures the production preview; records the default layout once the caption is on its first line. */
    private fun capturePhotoCaption(largeRtl: Boolean = false) {
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("hi "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                            ),
                        ),
                    ),
                ),
                false,
                byteArrayOf(),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, fontScale = if (largeRtl) 2f else 1f) {
                val direction = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Surface(Modifier.width(300.dp).testTag("photo-caption")) {
                        ChatRowPreviewLine(
                            preview = rememberMarkdownPreviewText(document, applyProfileDirection = false) { "Alice" },
                            fontStyle = FontStyle.Normal,
                            attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                            modifier = Modifier.testTag("photo-caption-text"),
                        )
                    }
                }
            }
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

    /** Captures resolved external URI/mention labels plus unresolved references using actual theme colors. */
    private fun capture(
        file: String,
        dark: Boolean,
    ) {
        val resolved = document()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = false, fontScale = 1f) {
                val layoutDirection = LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                    Surface(modifier = Modifier.width(400.dp).testTag("profile-references")) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            ProfileBubble(resolved, mine = false)
                            ProfileBubble(resolved, mine = true)
                            ChatRowPreviewLine(
                                preview =
                                    rememberMarkdownPreviewText(resolved, applyProfileDirection = false) { "Alice" },
                                fontStyle = FontStyle.Normal,
                                attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                            )
                            MarkdownMessageBody(
                                document = resolved,
                                mentionDisplayName = { null },
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("profile-references").captureRoboImage("src/test/snapshots/$file")
    }

    /** Uses production direction/AMOLED colors together so the capture exercises real label contrast. */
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

    /** Uses existing MDK vector identities in both typed native representations. */
    private fun document(): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            listOf(
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB)),
                        MarkdownInlineFfi.Text(" · "),
                        MarkdownInlineFfi.NostrUri(
                            MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                        ),
                    ),
                ),
            ),
            false,
            byteArrayOf(),
        )
}
