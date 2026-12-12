package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.chats.newchat.SELECTED_MEMBERS_CONFIRM_TAG
import dev.ipf.whitenoise.android.ui.chats.newchat.SelectedMembersReviewScreen
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Check
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w320dp-h780dp-mdpi")
class SelectedMemberAdminScreenshotTest : ShotsComposeV2Test() {
    @Test fun mixedRolesLight() = capture("invite_roles_light")

    /** While the invite is pending, Confirm is disabled. */
    @Test fun pendingRolesDisabled() {
        capture(null, busy = true)
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h1280dp-mdpi")
    fun mixedRolesLargeRtl() = capture("invite_roles_large_rtl", rtl = true)

    /** Toggling a privilege keeps the public review identity visible and changes only that person. */
    @Test fun roleControlKeepsIdentityVisible() = capture("invite_roles_control", toggle = true)

    /** Renders the selected-member admin screen with the given options; captures it when [name] is set. */
    private fun capture(
        name: String?,
        busy: Boolean = false,
        rtl: Boolean = false,
        toggle: Boolean = false,
    ) {
        val people =
            listOf(
                RecipientSearch.Candidate(
                    "aa".repeat(32),
                    "Alexandria Example Robinson",
                    "npub1424242424242424242424242424242424242424242424242424qamrcaj",
                ),
                RecipientSearch.Candidate(
                    "bb".repeat(32),
                    "Alexandria Example Robertson",
                    "npub1hwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwasxw04hu",
                ),
            )
        val roles = mutableStateListOf(people.first().accountIdHex)
        val state = ShotsFixtures.appState(listOf(ShotsFixtures.account("alice", "ee".repeat(32))), "alice")
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                SelectedMembersReviewScreen(
                    members = people,
                    appState = state,
                    busy = busy,
                    onBack = {},
                    onRemove = {},
                    onConfirm = {},
                    confirmIcon = Icons.Default.Check,
                    confirmLabel = stringResource(R.string.add_member),
                    initialAdminIds = roles.toSet(),
                    onInitialAdminChange = { member, admin ->
                        roles.remove(member.accountIdHex)
                        if (admin) roles.add(member.accountIdHex)
                    },
                )
            }
        }
        if (toggle) {
            val adminLabel =
                ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.admin)
            composeRule.onNodeWithContentDescription("$adminLabel, ${people.first().displayName}").performClick()
            composeRule.mainClock.advanceTimeBy(500)
            composeRule.onNodeWithContentDescription("$adminLabel, ${people.first().displayName}").assertIsOff()
            composeRule.onNodeWithText(people.first().displayName).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        } else if (name != null) {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        }
    }
}
