package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupActingAccountIdentity
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMemberReviewPair
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupActionIdentityScreenshotTest : ShotsComposeV2Test() {
    /** A member action must identify its recipient, never substitute the acting account. */
    @Test fun memberActionsUseRecipientAndRejectMissingTargets() {
        listOf(
            GroupDetailsConfirmationKind.RemoveMember,
            GroupDetailsConfirmationKind.TransferAdmin,
            GroupDetailsConfirmationKind.TransferThenLeave,
        ).forEach { kind ->
            assertEquals("recipient", groupActionMemberHex(kind, "actor", "recipient"))
            assertEquals(null, groupActionMemberHex(kind, "actor", null))
            assertEquals(null, groupActionMemberHex(kind, "actor", ""))
        }
    }

    /** Unknown bound identity cannot submit a destructive self-action. */
    @Test fun unresolvedSelfIdentityCannotConfirm() {
        var submitted = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                GroupDetailsConfirmation(
                    model = GroupDetailsConfirmationState.Leave("Garden club") { submitted += 1 },
                    onDismiss = {},
                    confirmEnabled = false,
                )
            }
        }
        composeRule.onNodeWithTag("confirmation.confirm").assertIsNotEnabled().performClick()
        assertEquals(0, submitted)
    }

    /** Captures the real warning and affected member/group in light mode. */
    @Test fun transferIdentityLight() = capture("light")

    /** Captures the same context in dark mode. */
    @Test fun transferIdentityDark() = capture("dark", dark = true)

    /** Removal retains both the affected person and the acting account. */
    @Test fun removalIdentityLight() = capture("remove_light", remove = true)

    /** AMOLED uses the same identity and transfer consequences. */
    @Test fun transferIdentityAmoled() = capture("amoled", dark = true, amoled = true)

    /** Keeps warning, identity and buttons reachable with large RTL text. */
    @Test fun transferIdentityLargeRtl() = capture("large_rtl", rtl = true)

    private fun capture(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        amoled: Boolean = false,
        remove: Boolean = false,
    ) {
        val state =
            emptyAppState(accounts = listOf(testAccount("Owner", "a".repeat(64))), activeAccountRef = "Owner")
                .withGroupReviewActorNpub()
        val hex = "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
        val npub = "npub1yqsjygeyy5nzw2pf9g4jctfw9ucrzv3nxs6nvdec8yark0pa8clst3m4tg"
        var submitted = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                GroupDetailsConfirmation(
                    model =
                        if (remove) {
                            GroupDetailsConfirmationState.RemoveMember("Private alias") { submitted += 1 }
                        } else {
                            GroupDetailsConfirmationState.TransferAdmin("Private alias") { submitted += 1 }
                        },
                    onDismiss = {},
                    identity = {
                        GroupActingAccountIdentity(state)
                        GroupMemberReviewPair(
                            appState = state,
                            group = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
                            member =
                                RecipientSearch.Candidate(
                                    hex,
                                    "Private alias",
                                    npub,
                                    searchProfile =
                                        UserProfileMetadataFfi("Public Alice", null, null, null, null, null, null),
                                ),
                        )
                    },
                )
            }
        }
        composeRule.onNodeWithTag("group.action.acting_account").assertExists()
        composeRule.onNodeWithText("Public Alice").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Garden club").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Private alias").assertDoesNotExist()
        composeRule.onAllNodesWithText(npub).assertCountEquals(0)
        composeRule.onAllNodesWithText(IdentityFormatter.short(npub, prefix = 10, suffix = 8)).assertCountEquals(1)
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/group_action_identity_$name.png")
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, submitted)
    }
}
