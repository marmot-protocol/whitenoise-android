package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMembersReviewDialog
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.group.LargeGroupInviteWarningBanner
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h640dp-mdpi")
class LargeGroupInviteWarningScreenshotTest : ShotsComposeTest() {
    /** Records the persistent warning against the light color scheme. */
    @Test fun warningLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(top = 24.dp).testTag(ROOT_TAG)) {
                        LargeGroupInviteWarningBanner()
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag(ROOT_TAG)
            .captureRoboImage("src/test/snapshots/large_group_invite_warning_light.png")
    }

    /** The member review carries the large-group warning with large text in RTL AMOLED mode. */
    @Test fun confirmationCarriesLargeGroupWarning() {
        val state = emptyAppState().withGroupReviewActorNpub()
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                Surface(Modifier.fillMaxSize()) {
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = listOf(MemberReviewGroup("garden", "Garden club", colorSeed = "garden")),
                        members = listOf(RecipientSearch.Candidate("b".repeat(64), "Alice", "")),
                        busy = false,
                        onDismiss = {},
                        onConfirm = {},
                        confirmLabel = "Add member",
                        initialAdminIds = setOf("b".repeat(64)),
                        onInitialAdminChange = { _, _ -> },
                        description = stringResource(R.string.large_group_invite_confirm_message),
                    )
                }
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val warning = context.getString(R.string.large_group_invite_confirm_message)
        composeRule.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Garden club", substring = true).assertExists()
        composeRule.onNodeWithContentDescription("Group ID, garden").assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription("Admin, Unknown")
            .performScrollTo()
            .assertIsOn()
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/large_group_invite_confirmation_amoled_large_rtl.png")
    }

    private companion object {
        const val ROOT_TAG = "large-group-warning-screenshot-root"
    }
}
