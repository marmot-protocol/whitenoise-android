package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.ui.common.BRAND_IMPERSONATION_BANNER_TAG
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Welcome request context card across known/followed, unknown stranger, and official White Noise invites in
 * light, dark, AMOLED, and 200% RTL typography, plus DM roster-row suppression and unknown-state omission.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InviteContextCardScreenshotTest : ShotsComposeTest() {
    /** Semantics expose the verified root domain without voicing the underscore local part. */
    @Test fun verifiedRootAddressReadsAsTheDomain() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                InviteContextCard(
                    context = knownGroupContext.copy(inviterNip05 = "_@sub.example.org"),
                    onOpenInviterProfile = null,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        composeRule.onNodeWithText("sub.example.org").assertIsDisplayed()
        composeRule.onNodeWithText("_@sub.example.org").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Verified Nostr address", useUnmergedTree = true).assertIsDisplayed()
    }

    /** Known followed inviter with verified NIP-05 and shared network context in light theme. */
    @Test fun knownInviterLight() = capture("known_light", knownGroupContext, dark = false)

    /** Known followed inviter stays legible on dark surfaces. */
    @Test fun knownInviterDark() = capture("known_dark", knownGroupContext, dark = true)

    /** AMOLED keeps sharp card outlines and connected row seams for known inviters. */
    @Test fun knownInviterAmoled() = capture("known_amoled", knownGroupContext, dark = true, amoled = true)

    /** At 200% RTL text every trust signal wraps cleanly and the inviter header remains tappable. */
    @Test fun knownInviterLargeRtl() = capture("known_large_rtl", knownGroupContext, dark = true, largeRtl = true)

    /** Unknown stranger group invite surfaces all caution signals and hides unverified identifiers in light theme. */
    @Test fun unknownGroupLight() = capture("unknown_group_light", unknownGroupContext, dark = false)

    /** Unknown stranger group invite keeps caution icons and copy legible in dark theme. */
    @Test fun unknownGroupDark() = capture("unknown_group_dark", unknownGroupContext, dark = true)

    /** AMOLED preserves caution contrast and crisp outlines for unknown stranger invites. */
    @Test fun unknownGroupAmoled() = capture("unknown_group_amoled", unknownGroupContext, dark = true, amoled = true)

    /** Unknown stranger group invite stays readable and scrollable at 200% RTL font scale. */
    @Test fun unknownGroupLargeRtl() =
        capture(
            "unknown_group_large_rtl",
            unknownGroupContext,
            dark = true,
            largeRtl = true,
        )

    /** Hardcoded official White Noise inviter shows the official verified badge without stranger-caution styling. */
    @Test fun officialInviterLight() = capture("official_light", officialInviterContext, dark = false)

    /** Direct-message invites omit the group roster signal while keeping follow, shared-group, and privacy copy. */
    @Test fun directMessageInviteOmitsGroupRosterSignal() {
        val dmContext = unknownGroupContext.copy(isGroupInvite = false, totalMemberCount = 2, knownMemberCount = 0)
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    InviteContextCard(
                        context = dmContext,
                        onOpenInviterProfile = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        composeRule.onNodeWithText("Not in your follows").assertIsDisplayed()
        composeRule.onNodeWithText("No groups in common").assertIsDisplayed()
        composeRule.onAllNodesWithText("network", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("Media and link previews stay off until you accept.").assertIsDisplayed()
    }

    /** Unread follow lists and incomplete shared-group reads omit unknown rows rather than claiming negatives. */
    @Test fun unknownFollowAndIncompleteSharedGroupsOmitNegativeRows() {
        val unknownState =
            unknownGroupContext.copy(
                isInviterFollowed = null,
                sharedGroupCount = null,
                isGroupInvite = false,
                totalMemberCount = 2,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    InviteContextCard(
                        context = unknownState,
                        onOpenInviterProfile = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        composeRule.onAllNodesWithText("Not in your follows").assertCountEquals(0)
        composeRule.onAllNodesWithText("No groups in common").assertCountEquals(0)
        composeRule.onNodeWithText("Media and link previews stay off until you accept.").assertIsDisplayed()
    }

    private fun capture(
        name: String,
        context: InviteTrustContext,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        var profileOpens = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    InviteContextCard(
                        context = context,
                        onOpenInviterProfile = { profileOpens++ },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        assertContextCopy(context)
        composeRule.onNodeWithTag(INVITE_CONTEXT_CARD_TAG).captureRoboImage(
            "src/test/snapshots/invite_context_card_$name.png",
        )
        composeRule.onNodeWithTag(INVITE_CONTEXT_HEADER_TAG).performClick()
        composeRule.runOnIdle { assertEquals(1, profileOpens) }
    }

    private fun assertContextCopy(context: InviteTrustContext) {
        val isOfficial = OfficialAccounts.isOfficialAccount(context.inviterAccountIdHex)
        if (isOfficial) {
            composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag(BRAND_IMPERSONATION_BANNER_TAG).assertDoesNotExist()
            composeRule.onNodeWithText("Not in your follows").assertIsDisplayed()
            composeRule.onNodeWithText("No groups in common").assertIsDisplayed()
        } else if (context.isInviterFollowed == true) {
            composeRule.onNodeWithText("You follow Alice").assertIsDisplayed()
            composeRule.onNodeWithText("3 groups in common").assertIsDisplayed()
            composeRule.onNodeWithText("2 of 4 other members are in your network").assertIsDisplayed()
        } else {
            composeRule.onNodeWithText("No verified identifier").assertIsDisplayed()
            composeRule.onNodeWithText("Not in your follows").assertIsDisplayed()
            composeRule.onNodeWithText("No groups in common").assertIsDisplayed()
            composeRule.onNodeWithText("No other members in your network").assertIsDisplayed()
        }
        composeRule.onNodeWithText("Media and link previews stay off until you accept.").assertIsDisplayed()
    }

    private companion object {
        val officialHex: String = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))

        val knownGroupContext =
            InviteTrustContext(
                inviterName = "Alice",
                inviterAccountIdHex = "1".repeat(64),
                inviterShortNpub = "npub1alice...98765432",
                inviterNip05 = "alice@nostr.example",
                inviterNip05Verified = true,
                isInviterFollowed = true,
                sharedGroupCount = 3,
                isGroupInvite = true,
                totalMemberCount = 5,
                knownMemberCount = 2,
                inviterPublishedName = "Alice",
            )

        val unknownGroupContext =
            InviteTrustContext(
                inviterName = "CryptoPromo",
                inviterAccountIdHex = "2".repeat(64),
                inviterShortNpub = "npub1unkno...11223344",
                inviterNip05 = "admin@unverified.example",
                inviterNip05Verified = false,
                isInviterFollowed = false,
                sharedGroupCount = 0,
                isGroupInvite = true,
                totalMemberCount = 6,
                knownMemberCount = 0,
                inviterPublishedName = "CryptoPromo",
            )

        val officialInviterContext =
            InviteTrustContext(
                inviterName = "White Noise Support",
                inviterAccountIdHex = officialHex,
                inviterShortNpub = "npub17292l...w65s4e8g",
                inviterNip05 = "support@whitenoise.chat",
                inviterNip05Verified = true,
                isInviterFollowed = false,
                sharedGroupCount = 0,
                isGroupInvite = false,
                totalMemberCount = 2,
                knownMemberCount = 0,
                inviterPublishedName = "White Noise Support",
            )
    }
}
