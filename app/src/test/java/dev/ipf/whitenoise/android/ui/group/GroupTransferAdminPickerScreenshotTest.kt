package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureDecision
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureSuccessor
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureTarget
import dev.ipf.whitenoise.android.ui.chats.ChatDepartureUi
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_FIRST_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.chats.newchat.REVIEW_SECOND_MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Exercise all three entrances to the transfer picker, including live identity and eligibility changes. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupTransferAdminPickerScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val self = detailsMember(DETAILS_SELF_HEX, local = true)
    private val bob = detailsMember(REVIEW_FIRST_MEMBER_HEX)
    private val nora = detailsMember(REVIEW_SECOND_MEMBER_HEX)
    private val group = detailsGroup()
    private val state =
        emptyAppState(
            profiles = mutableMapOf(bob.memberIdHex to profile("Bob")),
            accounts = listOf(testAccount(DETAILS_ACCOUNT_REF, DETAILS_SELF_HEX)),
            activeAccountRef = DETAILS_ACCOUNT_REF,
            accountIdHex = { input -> bob.memberIdHex.takeIf { input == REVIEW_FIRST_MEMBER_NPUB } },
        ).withGroupReviewActorNpub(bob.memberIdHex, REVIEW_FIRST_MEMBER_NPUB)
            .withGroupReviewActorNpub(nora.memberIdHex, REVIEW_SECOND_MEMBER_NPUB)
    private val conversation =
        detailsController(
            group,
            verifiedRoster = true,
            membersOverride = listOf(self, bob, nora),
            identity = GroupDetailsIdentityFixture(memberNames = mapOf(bob.memberIdHex to "Bob")),
            appStateOverride = state,
        ).controller
    private val chats = ChatsController(state, DETAILS_ACCOUNT_REF) { _, _ -> emptyList() }
    private val target = ChatDepartureTarget(group.groupIdHex, DETAILS_GROUP_NAME, false)
    private val decision = ChatDepartureDecision(target, listOf(bob, nora), chats)
    private val departure = ChatDepartureUi().also { it.decision = decision }
    private val search get() = composeRule.onNodeWithTag("entity.search")
    private val noraTag = "entity.choice.${nora.memberIdHex}"
    private val bobTag = "entity.choice.${bob.memberIdHex}"

    /** Removing a selected member dismisses the pending transfer confirmation. */
    @Test fun managementRechecksASelectedMemberBeforeConfirmation() {
        openDetailsPicker(leaving = false)
        checkHeldQueries { conversation.group = group.copy(admins = it) }
        search.performTextReplacement(REVIEW_SECOND_MEMBER_NPUB)
        composeRule.onNodeWithTag(noraTag).performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.runOnIdle { conversation.members = listOf(self, bob) }
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
    }

    /** Closing the picker after a rename leaves the group unchanged. */
    @Test fun leaveFromDetailsShowsTheNewNameAndCanCancel() {
        openDetailsPicker(leaving = true)
        checkHeldQueries { conversation.group = group.copy(admins = it) }
        capture("details_amoled")
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        search.assertDoesNotExist()
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
    }

    /** Bulk leave skips the group if the selected successor leaves before confirmation. */
    @Test fun bulkLeaveUsesTheSameRankingAndRejectsARemovedMember() {
        openBulkPicker()
        checkHeldQueries { chats.groupRecordsById = mapOf(target.groupId to group.copy(admins = it)) }
        search.performTextReplacement(REVIEW_SECOND_MEMBER_NPUB)
        composeRule.onNodeWithTag(noraTag).performClick()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        assertFalse(decision.answer.isCompleted)
        composeRule.runOnIdle { chats.applyLocalGroupDetails(group, listOf(self, bob)) }
        composeRule.onNodeWithTag("confirmation.confirm").assertDoesNotExist()
        assertSkipped()
    }

    /** Pasting a public key finds the member even after the encoded key falls out of the cache. */
    @Test fun bulkLeaveResolvesAPastedNpubEvenAfterTheEncodingWasEvicted() {
        openBulkPicker()
        composeRule.runOnIdle { state.profiles.npubs.clear() }
        search.performTextReplacement(REVIEW_FIRST_MEMBER_NPUB)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(bobTag)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
    }

    /** A hex search still reaches the named member at large text sizes. */
    @Test fun bulkLeaveCanFindANamedMemberByHexAndCancelAtLargeText() {
        openBulkPicker(largeRtl = true)
        search.performTextReplacement(REVIEW_FIRST_MEMBER_HEX)
        composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        capture("bulk_dark_large_rtl")
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        assertSkipped()
    }

    /** Opens the group details picker for either a transfer or a departure. */
    private fun openDetailsPicker(leaving: Boolean) {
        composeRule.setFeatureShotContent(darkTheme = true, amoled = true) {
            GroupDetailsScreen(appState = state, controller = conversation, onBack = {}, onLeft = {})
        }
        if (leaving) {
            composeRule.onNodeWithText(context.getString(R.string.leave_group)).performScrollTo().performClick()
        } else {
            composeRule.onNodeWithTag("chat_info.group_management").performScrollTo().performClick()
            composeRule.onNodeWithTag("chat_info.transfer_admin").performScrollTo().performClick()
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag("entity.search")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Shows the pending departure decision with the requested layout direction and text size. */
    private fun openBulkPicker(largeRtl: Boolean = false) {
        composeRule.setFeatureShotContent(darkTheme = true, rtl = largeRtl, fontScale = if (largeRtl) 2f else 1f) {
            ChatDepartureSuccessor(departure, state)
        }
        composeRule.waitUntil(5_000) { state.contactDisplayNameCached(bob.memberIdHex) == "Bob" }
    }

    /** Keeps the query active while the profile, nickname and admin role change. */
    private fun checkHeldQueries(updateAdmins: (List<String>) -> Unit) {
        search.performTextReplacement("Nora")
        composeRule.onNodeWithText(context.getString(R.string.no_matches)).assertIsDisplayed()
        composeRule.runOnIdle {
            state.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(nora.memberIdHex, null, "Nora", null))
        }
        composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
        composeRule.runOnIdle { state.setContactNickname(nora.memberIdHex, "Sky") }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        composeRule.runOnIdle { state.setContactNickname(nora.memberIdHex, "Nora Lee") }
        composeRule.onNodeWithTag(noraTag).assert(hasText("Nora Lee")).assertIsDisplayed()
        composeRule.runOnIdle { updateAdmins(group.admins + nora.memberIdHex) }
        composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        composeRule.runOnIdle { updateAdmins(group.admins) }
        composeRule.onNodeWithTag(noraTag).assertIsDisplayed()
        for (key in listOf(REVIEW_FIRST_MEMBER_NPUB, REVIEW_FIRST_MEMBER_HEX.uppercase())) {
            search.performTextReplacement(key)
            composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
            composeRule.onNodeWithTag(noraTag).assertDoesNotExist()
        }
        search.performTextReplacement("n")
        val rows = composeRule.onAllNodes(hasTestTag(bobTag) or hasTestTag(noraTag)).fetchSemanticsNodes()
        assertTrue(rows.first().config[SemanticsProperties.TestTag] == noraTag)
        composeRule.onNodeWithTag(bobTag).assertIsDisplayed()
    }

    /** Checks that the pending departure completed without choosing a successor. */
    private fun assertSkipped() {
        composeRule.waitForIdle()
        assertTrue(decision.answer.isCompleted)
        assertNull(runBlocking { decision.answer.await() })
    }

    /** Records the current transfer picker after live member updates. */
    private fun capture(name: String) {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/transfer_admin_$name.png")
    }
}
