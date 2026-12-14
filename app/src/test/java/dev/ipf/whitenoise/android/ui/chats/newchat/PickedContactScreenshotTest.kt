package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A public key outside the usual browse list must remain identifiable after search clears. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PickedContactScreenshotTest : ShotsComposeV2Test() {
    private val shortKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)

    @Test fun newGroupKeepsSelectedContactThroughSetup() =
        withKeyOnClipboard {
            val app = appWithContactOutsideBrowse()
            composeRule.setContent {
                ShotsTheme(darkTheme = true, amoled = true) {
                    NewGroupFlow(app, { _, _ -> }, {})
                }
            }
            paste()
            composeRule.onNodeWithText("Maya").performClick()
            assertContactChecked()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_pasted_member_amoled.png")
            composeRule.onNodeWithTag("new_group.continue").performClick()
            composeRule.onNodeWithText("Maya").assertIsDisplayed()
            composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/new_group_pasted_member_setup_amoled.png")
            composeRule.onNodeWithContentDescription("Back").performClick()
            assertContactChecked()
            composeRule.onNodeWithText("Maya").performClick()
            composeRule.onNodeWithText("Maya").assertDoesNotExist()
        }

    @Test fun shareUserKeepsAutomaticallySelectedContactVisible() =
        withKeyOnClipboard {
            val app = appWithContactOutsideBrowse()
            val picked = mutableStateListOf<RecipientSearch.Candidate>()
            var submissions = 0
            composeRule.setContent {
                ShotsTheme(darkTheme = true, amoled = true) {
                    ContactPickerScreen(
                        appState = app,
                        title = stringResource(R.string.share_user_title),
                        selected = picked,
                        onBack = {},
                        onConfirm = { submissions++ },
                        confirmLabel = stringResource(R.string.send),
                        autoSelectResolvedIdentifier = true,
                        navigation = WhiteNoiseTopBarNavigation.Close,
                    )
                }
            }
            paste()
            composeRule.waitUntil(timeoutMillis = 5_000) { picked.size == 1 }
            assertContactChecked()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/share_user_pasted_contact_amoled.png")
            composeRule.onNodeWithText("Maya").performClick()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
            assertEquals(0, submissions)
        }

    private fun appWithContactOutsideBrowse() =
        emptyAppState(
            profiles = mutableMapOf(REVIEW_FIRST_MEMBER_HEX to profile("Maya", "Maya")),
            accountIdHex = { ref -> REVIEW_FIRST_MEMBER_HEX.takeIf { ref == REVIEW_FIRST_MEMBER_NPUB } },
        ).also { app ->
            app.withGroupReviewActorNpub()
            app.profiles.npubs.put(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        }

    private fun withKeyOnClipboard(test: () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Contact", REVIEW_FIRST_MEMBER_NPUB))
        try {
            test()
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    private fun paste() {
        composeRule.onNodeWithContentDescription("Paste").performClick()
    }

    private fun assertContactChecked() {
        composeRule.onAllNodesWithText("Maya").assertCountEquals(1)
        composeRule.onNodeWithText("Maya").assertIsSelected().assertIsDisplayed()
        composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("No matches").assertDoesNotExist()
    }
}
