package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMembersReviewDialog
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.group.LargeGroupInviteWarningBanner
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
class LargeGroupInviteWarningScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Records the persistent warning against the light color scheme. */
    @Test
    fun warningLight() {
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

    /** Verifies the member review carries the large-group warning. */
    @Test
    fun confirmationCarriesLargeGroupWarning() {
        val state = emptyAppState().withGroupReviewActorNpub()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.fillMaxSize()) {
                    GroupMembersReviewDialog(
                        appState = state,
                        groups = listOf(MemberReviewGroup("garden", "Garden club")),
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
        composeRule.onNodeWithText("Garden club", substring = true).assertExists()
        composeRule.onNodeWithContentDescription("Group ID, garden").assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription("Admin, Unknown")
            .performScrollTo()
            .assertIsOn()
    }

    private companion object {
        const val ROOT_TAG = "large-group-warning-screenshot-root"
    }
}
