package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.applyProfileGroupDetails
import dev.ipf.whitenoise.android.state.presentGroupChangeStillSending
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.SELECTED_MEMBERS_CONFIRM_TAG
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost
import dev.ipf.whitenoise.android.ui.group.GroupMemberMenuAction
import dev.ipf.whitenoise.android.ui.group.GroupMemberSelectionPageTest
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundCoordinator
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * What the profile of a group member shows after a change to them. The profile opens over the real Members page and is
 * mounted as the shell mounts it: beside the chat rather than inside it, with the one top notice slot of the app.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileSheetGroupNoticeTest : GroupMemberSelectionPageTest() {
    private var chats: ChatsController? = null

    /** Closes the chat list before the member page's own cleanup. */
    @After
    fun closeChatList() {
        chats?.let {
            controller.appState.attachChatsController(null)
            it.onCleared()
        }
    }

    /** Making someone an admin is still being sent, and the open profile says so. */
    @Test
    fun makingAnAdminSaysThatItIsStillBeingSent() = stillSendingAfter(GroupMemberMenuAction.GrantAdmin, ANA)

    /** So does taking the role away. */
    @Test
    fun removingTheAdminRoleSaysThatItIsStillBeingSent() = stillSendingAfter(GroupMemberMenuAction.RevokeAdmin, BEN)

    /** And so does removing the person, whose profile stays open. */
    @Test
    fun removingThePersonSaysThatItIsStillBeingSent() = stillSendingAfter(GroupMemberMenuAction.RemoveMember, ANA)

    /** A finished change is announced there as well. */
    @Test
    fun aFinishedChangeIsAnnouncedInTheProfileToo() {
        openProfile(ANA)
        change(GroupMemberMenuAction.GrantAdmin)
        settle { controller.appState.transientNotice != null }
        inProfile(R.string.toast_admin_added).assertIsDisplayed()
    }

    /** The notice of another chat stays out of this profile, as it stays out of this chat. */
    @Test
    fun anotherChatsNoticeStaysOut() {
        openProfile(ANA)
        composeRule.runOnIdle { controller.appState.presentGroupChangeStillSending(ACCOUNT_REF, "another group") }
        composeRule.onNodeWithText(string(R.string.group_pending_commit_sending_title)).assertDoesNotExist()
    }

    /** The answer can come after the user went on to the groups in common, which show it too and publish it once. */
    @Test
    fun theNoticeFollowsTheUserToTheGroupsInCommon() {
        openProfile(ANA)
        val answer = CompletableDeferred<Unit>()
        native.onRole = { id, admin ->
            answer.await()
            native.setRole(id, admin, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
        }
        change(GroupMemberMenuAction.GrantAdmin)
        settle { native.roleCalls.isNotEmpty() }
        openGroupsInCommon(waitForMenu = false)
        assertNull(controller.appState.transientNotice)
        answer.complete(Unit)
        settle { controller.appState.transientNotice != null }
        assertStillSendingOnScreen()
        assertEquals(1L, controller.appState.transientNotice?.id)
    }

    /** Removing the person on that page is a change to this same chat, whose own notice is already on screen there. */
    @Test
    fun removingThePersonOnTheGroupsPageIsAnnouncedOnce() =
        removedOnTheGroupsPage(
            SendAcceptDispositionFfi.ACCEPTED_PENDING,
            R.string.group_pending_commit_sending_title,
        )

    /** A finished removal there is announced once too. */
    @Test
    fun aFinishedRemovalOnTheGroupsPageIsAnnouncedOnce() =
        removedOnTheGroupsPage(
            SendAcceptDispositionFfi.PUBLISHED,
            R.string.toast_member_removed,
        )

    /** The profile with the notice, in light. */
    @Test
    fun stillSendingLight() = capture(ShotsLook.Light, "light")

    /** The profile with the notice, in black. */
    @Test
    fun stillSendingAmoled() = capture(ShotsLook.Amoled, "amoled")

    /** The profile with the notice, on a narrow right-to-left screen with large text. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun stillSendingNarrowLargeRtl() = capture(ShotsLook.LargeRtl, "narrow_large_rtl")

    /** Takes [action] on [person] in their profile without a confirmation by a relay, and expects the notice there. */
    private fun stillSendingAfter(
        action: GroupMemberMenuAction,
        person: String,
    ) {
        openProfile(person)
        native.onRemove = { ids -> native.remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN) }
        native.onRole = { id, admin -> native.setRole(id, admin, SendAcceptDispositionFfi.COMPLETION_UNKNOWN) }
        change(action)
        settle { controller.appState.transientNotice != null }
        assertStillSendingOnScreen()
        assertEquals("nothing is sent twice", 1, native.calls.size + native.roleCalls.size)
        assertEquals(1L, controller.appState.transientNotice?.id)
        assertNull(controller.appState.toast)
    }

    /** Removes Ana from the chat on the page of her groups in common, and expects [title] there from one notice. */
    private fun removedOnTheGroupsPage(
        disposition: SendAcceptDispositionFfi,
        title: Int,
    ) {
        openProfile(ANA)
        native.onRemove = { ids -> native.remove(ids, disposition) }
        openGroupsInCommon()
        composeRule.onNodeWithTag(GROUP_MENU).performClick()
        composeRule.onNodeWithText("Remove Ana from Test Group").performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        settle { controller.appState.transientNotice != null && !groupListed() }
        inProfile(title).assertIsDisplayed()
        assertEquals(1L, controller.appState.transientNotice?.id)
        assertNull(controller.appState.toast)
    }

    /** Records the profile of someone who is being made an admin. The group already lists the new role here. */
    private fun capture(
        look: ShotsLook,
        name: String,
    ) {
        openProfile(ANA, look)
        native.onRole = { id, admin ->
            native.setRole(id, admin, SendAcceptDispositionFfi.COMPLETION_UNKNOWN, shown = true)
        }
        change(GroupMemberMenuAction.GrantAdmin)
        settle { controller.appState.transientNotice != null }
        assertStillSendingOnScreen()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/profile_group_change_sending_$name.png")
    }

    /** Opens [person]'s profile over the Members page of a chat with Ana, and with Ben as its other admin. */
    private fun openProfile(
        person: String,
        look: ShotsLook = ShotsLook.Light,
    ) {
        prepare(listOf(ANA, BEN), admins = listOf(SELF, BEN))
        val state = controller.appState
        chats =
            ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }.also {
                state.attachChatsController(it)
                it.applyChatListRow(UiOtherFixtures.chatListRow("group", "Test Group"))
                it.applyProfileGroupDetails(ACCOUNT_REF, native.state().details)
            }
        val notices = TopNoticeHost(SnackbarHostState(), notice = { state.transientNotice })
        val foreground = ProfileGroupForegroundState()
        val playback = ShellPlaybackHost(state) {}
        composeRule.setThemedContent(look) {
            CompositionLocalProvider(LocalTopNoticeHost provides notices, LocalShellPlaybackHost provides playback) {
                ProfileGroupForegroundCoordinator(
                    appState = state,
                    conversationController = controller,
                    profileGroupForegroundState = foreground,
                    secureWindowEnabled = null,
                    profileSecurePolicy = SecureFlagPolicy.Inherit,
                    onOpenConversation = { _, _, _ -> },
                    onDismissProfile = state::clearPresentedProfile,
                    onClosePicker = {},
                ) {
                    ConversationScope(controller, ACCOUNT_REF, "group") { Page() }
                }
            }
        }
        composeRule.runOnIdle { state.presentProfile(person) }
        settle { composeRule.onAllNodesWithTag(PROFILE_SHEET_ADMIN_ACTIONS_TAG).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Taps [action] in the open profile and confirms it. */
    private fun change(action: GroupMemberMenuAction) {
        composeRule.onNodeWithTag(adminActionRowTag(action)).performScrollTo().performClick()
        composeRule.onNodeWithTag(SELECTED_MEMBERS_CONFIRM_TAG).performClick()
    }

    /** Goes from the profile to its groups in common, as the user does. */
    private fun openGroupsInCommon(waitForMenu: Boolean = true) {
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.groups").performScrollTo().performClick()
        // The menu is unavailable during the role change, even while the group is visible.
        val tag = if (waitForMenu) GROUP_MENU else "groups_in_common.group.group"
        settle { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Whether the page lists the chat with its menu, so the person can be removed there. */
    private fun groupListed(): Boolean = composeRule.onAllNodesWithTag(GROUP_MENU).fetchSemanticsNodes().isNotEmpty()

    /** Asserts that the open profile shows the whole notice. */
    private fun assertStillSendingOnScreen() {
        inProfile(R.string.group_pending_commit_sending_title).assertIsDisplayed()
        inProfile(R.string.group_pending_commit_sending_body).assertIsDisplayed()
        val notice = checkNotNull(controller.appState.transientNotice)
        assertEquals(AppText.Resource(R.string.group_pending_commit_sending_title), notice.title)
        assertEquals(ConversationNoticeDestination(ACCOUNT_REF, "group"), notice.conversation)
    }

    /** The text [id] inside the profile's own window. */
    private fun inProfile(id: Int): SemanticsNodeInteraction {
        val inDialog = hasAnyAncestor(isDialog())
        return composeRule.onNode(hasText(string(id)) and inDialog)
    }

    /** The app's own text for [id]. */
    private fun string(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private companion object {
        const val GROUP_MENU = "groups_in_common.menu.group"
    }
}
