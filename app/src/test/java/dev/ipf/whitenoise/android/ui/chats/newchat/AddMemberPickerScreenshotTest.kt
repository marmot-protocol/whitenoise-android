package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.OFFICIAL_VERIFIED_BADGE_COMPACT_TAG
import dev.ipf.whitenoise.android.ui.group.AddMemberSelectionSaver
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChat
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** A group invitation must identify its recipients before and during review. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AddMemberPickerScreenshotTest : ShotsComposeV2Test() {
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()
    private val shortKey = IdentityFormatter.short(REVIEW_FIRST_MEMBER_NPUB, prefix = 10, suffix = 8)
    private var submissions = 0

    /** The badge follows a verified contact from the directory through the final invitation dialog. */
    @Test fun officialContactKeepsBadgeWhenSelected() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val app =
            appStateWithDirectChat(
                "peer",
                hex,
                mutableMapOf(hex to profile("White Noise Support", "White Noise Support")),
            )
        app.profiles.npubs.put(hex, SupportContact.NPUB)
        showPicker(app)
        val badge = composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true)
        badge.assertIsDisplayed()
        composeRule.onNodeWithText("White Noise Support").performClick()
        composeRule.onNodeWithText("White Noise Support").assertIsSelected()
        badge.assertIsDisplayed()
        assertEquals(hex, selected.single().accountIdHex)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_official_amoled.png")
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        val inDialog = hasAnyAncestor(isDialog())
        val official = hasTestTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG)
        composeRule.onNode(official and inDialog, useUnmergedTree = true).assertIsDisplayed()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val description = context.getString(R.string.official_account_badge_content_description)
        val member = hasTestTag("group.members.review.member")
        val spokenBadge = hasContentDescription(description, substring = true)
        val spokenKey = hasContentDescription(SupportContact.NPUB, substring = true)
        composeRule.onNode(member and inDialog and spokenBadge and spokenKey).assertIsDisplayed()
        composeRule.onAllNodes(inDialog and spokenBadge).assertCountEquals(1)
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/add_member_official_review_amoled.png")
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(0, submissions)
    }

    /** A standalone badge still announces the account status when only the key is a copy target. */
    @Test fun standaloneReviewAnnouncesOfficialStatus() {
        val hex = requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val app = emptyAppState()
        val member = RecipientSearch.Candidate(hex, "White Noise Support", SupportContact.NPUB)
        app.profiles.npubs.put(hex, SupportContact.NPUB)
        composeRule.setContent {
            ShotsTheme { GroupReviewPersonIdentity(app, member, "Member") }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val description = context.getString(R.string.official_account_badge_content_description)
        composeRule.onNodeWithContentDescription(description).assertIsDisplayed()
    }

    /** The name alone must never grant the badge in the confirmation dialog. */
    @Test fun matchingSupportNameDoesNotVerifyAnOrdinaryMember() {
        val name = "White Noise Support"
        val app = emptyAppState(profiles = mutableMapOf(REVIEW_FIRST_MEMBER_HEX to profile(name, name)))
        selected.add(RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, name, REVIEW_FIRST_MEMBER_NPUB))
        showPicker(app)
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNode(hasText(name) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        composeRule.onNodeWithTag(OFFICIAL_VERIFIED_BADGE_COMPACT_TAG, useUnmergedTree = true).assertDoesNotExist()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val description = context.getString(R.string.official_account_badge_content_description)
        composeRule.onNode(hasContentDescription(description, substring = true)).assertDoesNotExist()
    }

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

    /** A contact selected below the fold appears first when the user returns to the top. */
    @Test fun pickingFromTheBottomPinsTheNewSelection() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        repeat(12) {
            selected.add(RecipientSearch.Candidate(it.toString(16).padStart(64, '0'), "Guest $it", ""))
        }
        showPicker(app)
        val list = composeRule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(selected.size)
        composeRule.onNode(hasText("Maya") and isNotSelected()).performClick()
        assertEquals(REVIEW_FIRST_MEMBER_HEX, selected.first().accountIdHex)
        list.performScrollToIndex(0)
        composeRule.onNode(hasText("Maya") and isSelected()).assertIsDisplayed()
    }

    /** A search result outside the contact list stays visible at large font scales in RTL. */
    @Test fun selectedAboveContactsLargeRtl() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        selected.add(RecipientSearch.Candidate(REVIEW_SECOND_MEMBER_HEX, "Maya", REVIEW_SECOND_MEMBER_NPUB))
        showPicker(app, rtl = true)
        composeRule.onNode(hasText("Maya") and isSelected()).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_selected_large_rtl.png")
    }

    /** The name used to find a contact stays visible alongside their public identity. */
    @Test fun selectedContactKeepsLocalNickname() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX, profiles())
        app.setContactNickname(REVIEW_FIRST_MEMBER_HEX, "Mom")
        showPicker(app, amoled = false)
        composeRule.onNodeWithText("Mom").performClick()
        composeRule.onNodeWithText("Maya").assertIsSelected().assertIsDisplayed()
        composeRule.onNodeWithText("Local nickname: Mom").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_with_nickname_dark.png")
        composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).performClick()
        composeRule.onNode(hasText("Local nickname: Mom") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    /** A deleted private name must not reappear as a public display name. */
    @Test fun clearingNicknameFallsBackToPublicKey() {
        val app = appStateWithDirectChat("peer", REVIEW_FIRST_MEMBER_HEX)
        app.setContactNickname(REVIEW_FIRST_MEMBER_HEX, "Mom")
        showPicker(app)
        composeRule.onNodeWithText("Mom").performClick()
        composeRule.onNodeWithText("Local nickname: Mom").assertIsDisplayed()
        composeRule.runOnIdle { app.setContactNickname(REVIEW_FIRST_MEMBER_HEX, "") }
        composeRule.onNodeWithText("Local nickname: Mom").assertDoesNotExist()
        composeRule.onNodeWithText("Mom").assertDoesNotExist()
        composeRule.onNodeWithText(shortKey).assertIsSelected().assertIsDisplayed()
    }

    /** Recreation can restore a search result before the profile cache is warm. */
    @Test fun restoredSearchResultKeepsItsName() {
        val person = RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, "Maya", REVIEW_FIRST_MEMBER_NPUB)
        val restored =
            with(AddMemberSelectionSaver) {
                val saved = requireNotNull(SaverScope { true }.save(mutableStateListOf(person)))
                requireNotNull(restore(saved))
            }
        selected.addAll(restored)
        showPicker(emptyAppState())
        composeRule.onNodeWithText("Maya").assertIsSelected().assertIsDisplayed()
        composeRule.onNodeWithText(shortKey, useUnmergedTree = true).assertIsDisplayed()
    }

    /** A nameless key wraps in RTL. Tapping the empty end of a short line must uncheck the row. */
    @Test fun namelessMemberAtDoubleScale() {
        selected.add(RecipientSearch.Candidate(REVIEW_FIRST_MEMBER_HEX, "", REVIEW_FIRST_MEMBER_NPUB))
        showPicker(emptyAppState(), rtl = true, amoled = false, fontScale = 2f)
        composeRule.onNodeWithText(shortKey).assertIsSelected().assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_member_nameless_dark_rtl_200.png")
        val key = composeRule.onNodeWithText(shortKey, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        key.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val text = layouts.single()
        val last = text.lineCount - 1
        val left = text.getLineLeft(last)
        val right = text.getLineRight(last)
        val y = (text.getLineTop(last) + text.getLineBottom(last)) / 2
        assertTrue(last > 0 && left > 0f)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        try {
            key.performTouchInput { click(Offset((left + right) / 2, y)) }
            composeRule.waitForIdle()
            val copied = requireNotNull(clipboard.primaryClip).getItemAt(0)
            assertEquals(REVIEW_FIRST_MEMBER_NPUB, copied.text.toString())
            composeRule.onNodeWithText(shortKey).assertIsSelected()
            key.performTouchInput { click(Offset(left / 2, y)) }
            composeRule.onNodeWithTag(CONTACT_PICKER_CONFIRM_TAG).assertIsNotEnabled()
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** Two contacts who share a name but have distinct account keys. */
    private fun profiles() =
        mutableMapOf(
            REVIEW_FIRST_MEMBER_HEX to profile("Maya", "Maya"),
            REVIEW_SECOND_MEMBER_HEX to profile("Maya", "Maya"),
        )

    /** Opens the Garden club picker with known public keys for the actor and both contacts. */
    private fun showPicker(
        app: WhiteNoiseAppState,
        dark: Boolean = true,
        rtl: Boolean = false,
        amoled: Boolean = dark,
        fontScale: Float = if (rtl) 1.6f else 1f,
    ) {
        app.withGroupReviewActorNpub()
        app.profiles.npubs.put(REVIEW_FIRST_MEMBER_HEX, REVIEW_FIRST_MEMBER_NPUB)
        app.profiles.npubs.put(REVIEW_SECOND_MEMBER_HEX, REVIEW_SECOND_MEMBER_NPUB)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                ContactPickerScreen(
                    appState = app,
                    title = stringResource(R.string.add_member),
                    selected = selected,
                    onBack = {},
                    onConfirm = { submissions++ },
                    confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
                    confirmLabel = stringResource(R.string.add_member),
                    autoSelectResolvedIdentifier = true,
                    reviewGroup = MemberReviewGroup("garden", "Garden club", colorSeed = "garden"),
                    onInitialAdminChange = { _, _ -> },
                )
            }
        }
    }
}
