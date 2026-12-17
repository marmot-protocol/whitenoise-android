package dev.ipf.whitenoise.android.ui.profile

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingProfileGroupContext
import dev.ipf.whitenoise.android.state.presentProfileInGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundCoordinator
import dev.ipf.whitenoise.android.ui.navigation.ProfileGroupForegroundState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.share.chatRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ProfileSheetEntryPointTest {
    @Test fun replacementPresentationOwnsItsOriginAndClearingRetiresIt() {
        val first =
            androidx.compose.ui.geometry
                .Rect(10f, 20f, 90f, 70f)
        val replacement =
            androidx.compose.ui.geometry
                .Rect(20f, 80f, 300f, 140f)
        val state = renderProfile { it.presentProfile(TARGET_NPROFILE, origin = first) }
        val initial = state.pendingProfilePresentationId
        composeRule.runOnIdle {
            assertEquals(first, state.pendingProfileOrigin)
            state.presentProfile(TARGET_NPROFILE, groupsInCommon = true, origin = replacement)
            assertTrue(state.pendingProfilePresentationId > initial)
            assertEquals(replacement, state.pendingProfileOrigin)
        }
        composeRule.onNodeWithTag("groups_in_common.list").assertExists()
        composeRule.runOnIdle {
            state.presentProfile(TARGET_NPROFILE)
            assertEquals(null, state.pendingProfileOrigin)
            val beforeClear = state.pendingProfilePresentationId
            state.clearPresentedProfile()
            assertTrue(state.pendingProfilePresentationId > beforeClear)
            assertEquals(null, state.pendingProfileOrigin)
        }
    }

    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** A hidden chat list a test attached, released after the test. */
    private var attachedChats: Pair<WhiteNoiseAppState, ChatsController>? = null

    @After
    fun detachChats() {
        attachedChats?.let { (state, chats) ->
            composeRule.runOnIdle {
                state.attachChatsController(null)
                chats.onCleared()
            }
        }
    }

    /** A member-list profile keeps its group for this one sheet; the next profile drops it (#4892). */
    @Test fun memberListProfileOwnsItsGroupContextForOnePresentation() {
        val groupContext = ProfileGroupContext(ACTIVE_ACCOUNT_REF, SHARED_GROUP_ID, TARGET_HEX)
        val state = renderProfile { it.presentProfileInGroup(TARGET_NPROFILE, groupContext) }
        composeRule.runOnIdle {
            assertEquals(groupContext, state.pendingProfileGroupContext)
            state.presentProfile(TARGET_NPROFILE)
            assertNull(state.pendingProfileGroupContext)
        }
    }

    /** A direct message or other ordinary entry point still opens a profile with no group context. */
    @Test fun groupEntryWithoutContextOpensAnOrdinaryProfile() {
        val state = renderProfile { it.presentProfileInGroup(TARGET_NPROFILE, null) }
        composeRule.runOnIdle {
            assertEquals(TARGET_NPROFILE, state.pendingProfileNpub)
            assertNull(state.pendingProfileGroupContext)
        }
    }

    @Test fun unknownFollowStateLeavesTheQuickActionDisabled() {
        renderProfile { it.presentProfile(TARGET_NPROFILE) }
        // No engine is attached, so the follow read fails and the state stays
        // unknown — the control must be dead rather than offering a guess.
        composeRule.onNodeWithTag(PROFILE_FOLLOW_ACTION_TAG).assertIsNotEnabled()
    }

    /** Follow is in the scrollable action group, while Message remains available in the pinned bottom bar. */
    @Test fun followScrollsWhileMessageStaysPinned() {
        renderProfile { it.presentProfile(TARGET_NPROFILE) }
        composeRule.onNodeWithTag(PROFILE_FOLLOW_ACTION_TAG).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.message)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_QUICK_ACTIONS_TAG).assertDoesNotExist()
    }

    @Test fun unavailableCallActionsDoNotOccupyThePrimaryActionRow() {
        renderProfile { it.presentProfile(TARGET_NPROFILE) }
        composeRule.onNodeWithText(app.getString(R.string.quick_action_audio)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.quick_action_video)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.profile_follow)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.message)).assertExists()
    }

    @Test fun ownProfileDoesNotOfferContactActions() {
        renderProfile { it.presentProfile(SELF_NPROFILE) }
        composeRule.onNodeWithTag(PROFILE_QUICK_ACTIONS_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.message)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.profile_follow)).assertDoesNotExist()
    }

    @Test fun directMembershipEntryOpensTheExistingGroupsDestination() {
        renderProfile { it.presentProfile(TARGET_NPROFILE, groupsInCommon = true) }
        composeRule.onNodeWithTag("groups_in_common.list").assertExists()
        composeRule.onNodeWithTag("groups_in_common.add").assertExists()
    }

    @Test fun directGroupsHeaderBackDismissesToTheCallingSurface() {
        val state = renderProfile { it.presentProfile(TARGET_NPROFILE, groupsInCommon = true) }
        composeRule.onNodeWithTag("groups_in_common.list").assertExists()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.runOnIdle { assertEquals(null, state.pendingProfileNpub) }
        composeRule.onNodeWithTag("groups_in_common.list").assertDoesNotExist()
        composeRule.onNodeWithText(OWNER_SURFACE).assertIsDisplayed()
    }

    @Test fun profileWithoutSharedGroupsHasNoGroupsInCommonRow() {
        renderProfile { it.presentProfile(TARGET_NPROFILE) }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.add_to_group").assertExists()
        composeRule.onNodeWithTag("person_profile.groups").assertDoesNotExist()
    }

    @Test fun inProfileGroupsHeaderBackRetainsTheProfile() {
        val state =
            renderProfile {
                attachSharedGroup(it)
                it.presentProfile(TARGET_NPROFILE)
            }
        composeRule.onNodeWithTag("person_profile.groups_hub").performScrollTo().performClick()
        composeRule.onNodeWithTag("person_profile.groups").performScrollTo().performClick()
        composeRule.onNodeWithTag("groups_in_common.list").assertExists()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.runOnIdle { assertEquals(TARGET_NPROFILE, state.pendingProfileNpub) }
        composeRule.onNodeWithTag("groups_in_common.list").assertDoesNotExist()
        composeRule.onNodeWithTag("person_profile.groups").assertExists()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.onNodeWithTag(PROFILE_FOLLOW_ACTION_TAG).assertExists()
    }

    private fun renderProfile(present: (WhiteNoiseAppState) -> Unit): WhiteNoiseAppState {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACTIVE_ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                accountIdHexResolver = { reference ->
                    when (reference) {
                        TARGET_NPROFILE -> TARGET_HEX
                        SELF_NPROFILE -> ACTIVE_ACCOUNT_HEX
                        else -> null
                    }
                },
            )
        present(appState)
        composeRule.setUiOtherContent {
            ProfileGroupForegroundCoordinator(
                appState = appState,
                conversationController = null,
                profileGroupForegroundState = ProfileGroupForegroundState(),
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> },
                onDismissProfile = appState::clearPresentedProfile,
                onClosePicker = {},
            ) { Text(OWNER_SURFACE) }
        }
        composeRule.waitForIdle()
        return appState
    }

    /** Attaches a hidden chat list holding one group whose roster has both the active account and the target. */
    private fun attachSharedGroup(state: WhiteNoiseAppState) {
        val shared = personTestGroup(SHARED_GROUP_ID, "Shared group", members = listOf(ACTIVE_ACCOUNT_HEX, TARGET_HEX))
        val chats = ChatsController(state, ACTIVE_ACCOUNT_REF) { _, _ -> emptyList() }
        state.attachChatsController(chats)
        chats.setChatListVisible(false)
        chats.applyChatListRow(
            chatRow(SHARED_GROUP_ID).copy(
                title = shared.group.name,
                groupName = shared.group.name,
                conversationKind = ChatConversationKindFfi.GROUP,
            ),
        )
        chats.applyLocalGroupDetails(shared.group, checkNotNull(shared.memberSnapshot).members)
        attachedChats = state to chats
    }

    /** Returns the running active account summary for the profile sheet. */
    private fun activeAccount() = UiOtherFixtures.account(ACTIVE_ACCOUNT_REF, ACTIVE_ACCOUNT_HEX)

    private companion object {
        const val ACTIVE_ACCOUNT_REF = "active"
        const val ACTIVE_ACCOUNT_HEX =
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val TARGET_HEX =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val TARGET_NPROFILE = "nprofile-test-alice"
        const val SELF_NPROFILE = "nprofile-test-self"
        const val OWNER_SURFACE = "Chat list shell"
        const val SHARED_GROUP_ID = "shared-group"
    }
}
