package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChat
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A group invitation must identify its recipients before and during review. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AddMemberPickerScreenshotTest : ShotsComposeV2Test() {
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()
    private val shortKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
    private var submissions = 0

    /** Pasting someone outside the directory leaves a checked row. Cancel keeps it editable. */
    @Test fun pastedMemberStaysVisibleThroughReview() {
        val app =
            emptyAppState(
                profiles = mutableMapOf(REVIEW_FIRST_MEMBER_HEX to profile("Maya", "Maya")),
                accountIdHex = { ref -> REVIEW_FIRST_MEMBER_HEX.takeIf { ref == REVIEW_FIRST_MEMBER_NPUB } },
            )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Contact", REVIEW_FIRST_MEMBER_NPUB))
        try {
            showPicker(app)
            composeRule.onNodeWithContentDescription("Paste").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { selected.size == 1 }
            composeRule.onNodeWithText("No matches").assertDoesNotExist()
            composeRule.onNodeWithText("Maya").assertIsSelected().assertIsDisplayed()
            composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_pasted_amoled.png")
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
            composeRule.onNode(hasText("Maya") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            composeRule.onNode(hasText(shortKey) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/add_member_pasted_review_amoled.png")
            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.onNodeWithText("Maya").assertIsSelected().performClick()
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
            assertEquals(0, submissions)
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** Two people with the same name must stay distinguishable and appear only once each. */
    @Test fun contactJoinsTheTopOnce() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        selected.add(RecipientSearch.Candidate(REVIEW_SECOND_MEMBER_HEX, "Maya", REVIEW_SECOND_MEMBER_NPUB))
        showPicker(app, dark = false)
        composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNode(hasText("Maya") and isNotSelected()).performClick()
        composeRule.onAllNodesWithText("Maya").assertCountEquals(2)
        composeRule.onAllNodes(hasText("Maya") and isSelected()).assertCountEquals(2)
        composeRule.onAllNodesWithText(shortKey, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(REVIEW_FIRST_MEMBER_HEX, selected.first().accountIdHex)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_selected_light.png")
        composeRule.onNode(hasText(shortKey) and isSelected()).performClick()
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        val remainingKey = IdentityFormatter.short(REVIEW_SECOND_MEMBER_NPUB, prefix = 10, suffix = 8)
        composeRule.onNode(hasText(shortKey) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        composeRule.onNode(hasText(remainingKey) and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    /** Selecting a contact below the fold brings the new checked row back into view. */
    @Test fun pickingFromTheBottomRevealsTheNewSelection() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        repeat(12) {
            selected.add(RecipientSearch.Candidate(it.toString(16).padStart(64, '0'), "Guest $it", ""))
        }
        showPicker(app)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(selected.size)
        composeRule.onNode(hasText("Maya") and isNotSelected()).performClick()
        composeRule.onNode(hasText("Maya") and isSelected()).assertIsDisplayed()
        assertEquals(REVIEW_FIRST_MEMBER_HEX, selected.first().accountIdHex)
    }

    /** A search result outside the contact list stays visible at large font scales in RTL. */
    @Test fun selectedAboveContactsLargeRtl() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        selected.add(RecipientSearch.Candidate(REVIEW_SECOND_MEMBER_HEX, "Maya", REVIEW_SECOND_MEMBER_NPUB))
        showPicker(app, rtl = true)
        composeRule.onNode(hasText("Maya") and isSelected()).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_selected_large_rtl.png")
    }

    private fun profiles() =
        mutableMapOf(
            REVIEW_FIRST_MEMBER_HEX to profile("Maya", "Maya"),
            REVIEW_SECOND_MEMBER_HEX to profile("Maya", "Maya"),
        )

    private fun showPicker(
        app: WhiteNoiseAppState,
        dark: Boolean = true,
        rtl: Boolean = false,
    ) {
        app.withGroupReviewActorNpub()
        app.profiles.npubs.put(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        app.profiles.npubs.put(REVIEW_SECOND_MEMBER_HEX, REVIEW_SECOND_MEMBER_NPUB)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = if (rtl) 1.6f else 1f, rtl = rtl) {
                ContactPickerScreen(
                    appState = app,
                    title = stringResource(R.string.add_member),
                    selected = selected,
                    onBack = {},
                    onConfirm = { submissions++ },
                    confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
                    confirmLabel = stringResource(R.string.add_member),
                    autoSelectResolvedIdentifier = true,
                    reviewGroup = MemberReviewGroup("garden", "Garden club"),
                    onInitialAdminChange = { _, _ -> },
                )
            }
        }
    }
}
