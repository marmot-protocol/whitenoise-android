package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_DETAILS_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPROFILE
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.shortenedBech32
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Message details on the shared top bar: start-aligned title, Back arrow and the page's bar colour. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class MessageDetailsChromeScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun detailsLight() = capture("message_details_light", CaptureStyle(dark = false))

    @Test fun detailsResolvedMentionsLight() {
        val unknownNpub = "npub1" + "z".repeat(58)
        capture(
            "message_details_resolved_mentions_light",
            CaptureStyle(dark = false),
            record = record(plaintext = "See you @$MEMBER_NPUB", contentTokens = resolvedMentionsTokens(unknownNpub)),
            mentionDisplayName = ::resolvedMentionName,
            verifyContent = {
                composeRule
                    .onNodeWithText(expectedResolvedMentionsText(unknownNpub))
                    .assertIsDisplayed()
            },
        )
    }

    @Test fun detailsResolvedMentionsAmoledRtlLarge() {
        val unknownNpub = "npub1" + "z".repeat(58)
        capture(
            "message_details_resolved_mentions_amoled_rtl_large",
            CaptureStyle(dark = true, amoled = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl),
            record = record(plaintext = "See you @$MEMBER_NPUB", contentTokens = resolvedMentionsTokens(unknownNpub)),
            mentionDisplayName = ::resolvedMentionName,
            verifyContent = {
                composeRule
                    .onNodeWithText(expectedResolvedMentionsText(unknownNpub))
                    .assertIsDisplayed()
            },
        )
    }

    /** Renders a received message's details, records the page and checks that Back dismisses it once. */
    private fun capture(
        name: String,
        style: CaptureStyle,
        record: AppMessageRecordFfi = record(),
        mentionDisplayName: ((String) -> String?)? = null,
        verifyContent: () -> Unit = {},
    ) {
        var dismissed = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = style.dark, amoled = style.amoled, fontScale = style.fontScale) {
                CompositionLocalProvider(LocalLayoutDirection provides style.layoutDirection) {
                    MessageDetailsScreen(
                        record = record,
                        status = MessageStatus.Received,
                        mine = false,
                        senderDisplayName = "Alice",
                        senderNpub = "npub1alice",
                        senderAvatarUrl = null,
                        reactions = emptyList(),
                        recipients = emptyList(),
                        attachmentLabels = emptyList(),
                        onDismissRequest = { dismissed++ },
                        onCopy = {},
                        mentionDisplayName = mentionDisplayName,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        verifyContent()
        composeRule.onNodeWithTag(MESSAGE_DETAILS_TAG).captureRoboImage("src/test/snapshots/$name.png")
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }

    private fun resolvedMentionsTokens(unknownNpub: String) =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("See you "),
                            MarkdownInlineFfi.NostrMention(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
                            ),
                            MarkdownInlineFfi.Text(" and "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                            ),
                            MarkdownInlineFfi.Text(" plus "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, unknownNpub),
                            ),
                            MarkdownInlineFfi.Text(" (code "),
                            MarkdownInlineFfi.Code(MEMBER_NPUB),
                            MarkdownInlineFfi.Text(")."),
                        ),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )

    private fun resolvedMentionName(bech32: String): String? =
        when (bech32) {
            MEMBER_NPUB -> "Alice"
            MEMBER_NPROFILE -> "🦫"
            else -> null
        }

    private fun expectedResolvedMentionsText(unknownNpub: String): String =
        "See you @Alice and @🦫 plus " +
            "@${shortenedBech32(unknownNpub)} (code $MEMBER_NPUB)."

    private fun record(
        plaintext: String = "See you at the garden at six.",
        contentTokens: MarkdownDocumentFfi = EMPTY_DOCUMENT,
    ) = AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = "aa".repeat(32),
        direction = "received",
        groupIdHex = "bb".repeat(32),
        sender = "cc".repeat(32),
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = 9uL,
        tags = emptyList(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = 1_800_000_000uL,
        receivedAt = 1_800_000_000uL,
        sticker = null,
    )

    private data class CaptureStyle(
        val dark: Boolean,
        val amoled: Boolean = false,
        val fontScale: Float = 1f,
        val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    )

    private companion object {
        val EMPTY_DOCUMENT =
            MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = byteArrayOf())
    }
}
