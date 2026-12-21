package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ExternalTreeInviteCardScreenshotTest : ShotsComposeTest() {
    /** The card names the group, its sender and the outside host before the user agrees to contact it. */
    @Test fun inviteLight() = capture(dark = false, amoled = false, largeRtl = false, name = "light")

    /** Dark theme keeps the host note readable above the chat rows. */
    @Test fun inviteDark() = capture(dark = true, amoled = false, largeRtl = false, name = "dark")

    /** In RTL at 200% text the bounded card scrolls from the disclosure to both actions. */
    @Test
    fun inviteAmoledLargeRtl() = capture(dark = true, amoled = true, largeRtl = true, name = "amoled_large_rtl")

    /** Without a sender or group name the card still names the host, and a look-alike host shows its ASCII form. */
    @Test fun anonymousInviteNamesTheHost() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(
                    invite =
                        INVITE.copy(
                            transportSenderHex = null,
                            unverifiedGroupName = null,
                            externalHosts =
                                listOf(
                                    ExternalTreeInviteHostFfi(
                                        ascii = "xn--blssom-wxa.example",
                                        unicode = "blössom.example",
                                    ),
                                ),
                        ),
                    senderName = null,
                    enabled = true,
                    onDecline = {},
                    onLoad = {},
                )
            }
        }
        composeRule.onNodeWithText("Group invite").assertIsDisplayed()
        composeRule.onNodeWithText("blössom.example (xn--blssom-wxa.example)", substring = true).assertIsDisplayed()
    }

    /** Both actions wait while another invite's answer is running. */
    @Test fun actionsAreDisabledWhileAnotherAnswerRuns() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(INVITE, senderName = "Bob", enabled = false, onDecline = {}, onLoad = {})
            }
        }
        composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG).assertIsNotEnabled()
        composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG).assertIsNotEnabled()
    }

    /** Captures the themed card and verifies both actions remain reachable in its scroll area. */
    private fun capture(
        dark: Boolean,
        amoled: Boolean,
        largeRtl: Boolean,
        name: String,
    ) {
        var loads = 0
        var declines = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                ExternalTreeInviteCard(
                    invite = INVITE,
                    senderName = "Bob",
                    enabled = true,
                    onDecline = { declines++ },
                    onLoad = { loads++ },
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        composeRule.onNodeWithText("Book club").assertIsDisplayed()
        composeRule.onNodeWithText("Invited to chat by Bob", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("media.example.org", substring = true).assertIsDisplayed()
        val load = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG)
        val decline = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG)
        if (largeRtl) load.performScrollTo()
        composeRule
            .onNodeWithTag(EXTERNAL_TREE_INVITE_TAG)
            .captureRoboImage("src/test/snapshots/external_tree_invite_$name.png")
        load.assertIsDisplayed().performClick()
        if (largeRtl) decline.performScrollTo()
        decline.assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, loads)
            assertEquals(1, declines)
        }
    }

    private companion object {
        val INVITE =
            PendingExternalTreeInviteFfi(
                deliveryIdHex = "a".repeat(64),
                transportSenderHex = "b".repeat(64),
                unverifiedGroupIdHex = "c".repeat(64),
                unverifiedGroupName = "Book club",
                unverifiedGroupDescription = null,
                externalHosts =
                    listOf(ExternalTreeInviteHostFfi(ascii = "media.example.org", unicode = "media.example.org")),
                blobSize = 2_000_000u,
                receivedAt = 1_790_000_000uL,
                availableUntil = 1_790_600_000uL,
            )
    }
}
