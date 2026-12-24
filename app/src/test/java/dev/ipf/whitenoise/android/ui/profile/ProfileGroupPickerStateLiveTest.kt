package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.GroupRosterChangeResult
import dev.ipf.whitenoise.android.state.GroupRosterQueueOwner
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.groupsInvitingProfile
import dev.ipf.whitenoise.android.state.profileAddableGroupsState
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A profile group picker follows group changes while the chat list is hidden behind a conversation. */
@RunWith(RobolectricTestRunner::class)
class ProfileGroupPickerStateLiveTest {
    @get:Rule val composeRule = createComposeRule()

    /** Losing admin rights drops a group from Add to a group although the visible chat list stays frozen. */
    @Test fun hiddenAdminChangeRefreshesTheAddToGroupsPicker() {
        val appState = emptyAppState()
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        val adminGroup = group(GROUP).copy(name = "Group", admins = listOf(ACCOUNT_HEX))
        appState.attachChatsController(controller)
        controller.setChatListVisible(false)
        controller.applyChatListRow(chatRow(GROUP))
        val roster =
            listOf(member(ACCOUNT_HEX, local = true), member(PEER_B, local = false), member(THIRD, local = false))
        controller.applyLocalGroupDetails(adminGroup, roster)
        lateinit var state: ProfileGroupPickerState
        composeRule.setContent {
            state =
                rememberProfileGroupPickerState(
                    appState,
                    PEER_A,
                    ProfileAccountWideGroups(),
                    WhiteNoiseAppState::profileAddableGroupsState,
                )
        }
        composeRule.runOnIdle { assertEquals(listOf(GROUP), state.groups.map { it.group.groupIdHex }) }
        val frozen = controller.items
        composeRule.runOnIdle {
            controller.applyLocalGroupUpdate(adminGroup.copy(admins = emptyList()))
            // A draft change behind the open conversation recomputes the hidden projection synchronously, so the
            // test does not depend on the debounced recompute reaching the main looper.
            controller.onDraftSortOrderChanged()
        }
        composeRule.runOnIdle {
            assertTrue(state.groups.isEmpty())
            assertEquals(frozen, controller.items)
        }
    }

    /** A group whose invite for this person is still pending is offered again only once that invite is cancelled. */
    @Test fun aPendingInviteHidesTheGroupUntilItIsCancelled() {
        val appState = emptyAppState()
        val state = openPicker(appState)
        val owner = rosterOwner(appState)
        val blocker = CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        composeRule.runOnIdle {
            assertEquals(listOf(GROUP), offered(state))
            scope.launch {
                appState.groupRosterChanges.submit(owner, OptimisticGroupRosterMutation.Remove(THIRD)) { _, _ ->
                    blocker.await()
                    GroupRosterChangeResult(listOf(true))
                }
            }
            scope.launch {
                val invite = OptimisticGroupRosterMutation.Invite(listOf(PEER_A.uppercase()))
                appState.groupRosterChanges.submit(owner, invite) { _, _ -> error("a cancelled invite ran") }
            }
        }
        composeRule.runOnIdle {
            assertTrue(offered(state).isEmpty())
            assertTrue(appState.groupRosterChanges.cancelPendingInvite(owner, PEER_A))
        }
        composeRule.runOnIdle { assertEquals(listOf(GROUP), offered(state)) }
        composeRule.runOnIdle { blocker.complete(Unit) }
    }

    /** A failed invite makes the group available again, so the person can be invited from their profile. */
    @Test fun aFailedInviteOffersTheGroupAgain() {
        val appState = emptyAppState()
        val state = openPicker(appState)
        val release = CompletableDeferred<Unit>()
        composeRule.runOnIdle {
            CoroutineScope(Dispatchers.Unconfined).launch {
                val invite = OptimisticGroupRosterMutation.Invite(listOf(PEER_A))
                appState.groupRosterChanges.submit(rosterOwner(appState), invite) { _, _ ->
                    release.await()
                    GroupRosterChangeResult(listOf(false))
                }
            }
        }
        composeRule.runOnIdle {
            assertTrue(offered(state).isEmpty())
            release.complete(Unit)
        }
        composeRule.runOnIdle { assertEquals(listOf(GROUP), offered(state)) }
    }

    /** A running Add to groups operation hides its groups from the invited person only, until each result is known. */
    @Test fun aRunningAddToGroupsOperationHidesItsGroupsUntilTheySettle() {
        val appState = emptyAppState()
        val state = openPicker(appState)
        val release = CompletableDeferred<ProfileGroupInviteResult>()
        composeRule.runOnIdle {
            assertEquals(listOf(GROUP), offered(state))
            val targets = listOf(ProfileGroupInviteTarget(GROUP.uppercase(), "Group"))
            val started =
                appState.profileGroupInvites.start(ACCOUNT_REF, PEER_A.uppercase(), "Peer", targets, { true }) { _, _ ->
                    release.await()
                }
            assertTrue(started)
        }
        composeRule.runOnIdle {
            assertTrue(offered(state).isEmpty())
            assertTrue(appState.groupsInvitingProfile(PEER_B).isEmpty())
            release.complete(ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("offline"), "")))
        }
        composeRule.runOnIdle { assertEquals(listOf(GROUP), offered(state)) }
    }

    /** Adding someone else to groups leaves this person's list as it is, however many of their groups settle. */
    @Test fun anOperationForAnotherPersonDoesNotProjectAgain() {
        val appState = emptyAppState()
        var projections = 0
        val state =
            openPicker(appState) { target, accountWide ->
                projections++
                profileAddableGroupsState(target, accountWide)
            }
        composeRule.waitForIdle()
        val settled = projections
        val release = CompletableDeferred<ProfileGroupInviteResult>()
        composeRule.runOnIdle {
            val targets = listOf(ProfileGroupInviteTarget(GROUP, "Group"), ProfileGroupInviteTarget(THIRD, "Third"))
            assertTrue(
                appState.profileGroupInvites.start(ACCOUNT_REF, PEER_B, "Peer", targets, { true }) { _, _ ->
                    release.await()
                },
            )
        }
        composeRule.runOnIdle {
            assertEquals(setOf(GROUP, THIRD), appState.groupsInvitingProfile(PEER_B))
            assertEquals(settled, projections)
            release.complete(ProfileGroupInviteResult.Failed(ErrorPresentation(AppText.Plain("offline"), "")))
        }
        composeRule.runOnIdle {
            assertTrue(appState.groupsInvitingProfile(PEER_B).isEmpty())
            assertEquals(settled, projections)
            assertEquals(listOf(GROUP), offered(state))
        }
    }

    /** Composes the Add to Groups picker for [PEER_A] over one group the active account administers. */
    private fun openPicker(
        appState: WhiteNoiseAppState,
        project: ProfileGroupPickerProjection = WhiteNoiseAppState::profileAddableGroupsState,
    ): () -> ProfileGroupPickerState {
        val controller = ChatsController(appState, ACCOUNT_REF) { _, _ -> emptyList() }
        appState.attachChatsController(controller)
        controller.applyChatListRow(chatRow(GROUP))
        controller.applyLocalGroupDetails(
            group(GROUP).copy(name = "Group", admins = listOf(ACCOUNT_HEX)),
            listOf(member(ACCOUNT_HEX, local = true), member(PEER_B, local = false), member(THIRD, local = false)),
        )
        lateinit var state: ProfileGroupPickerState
        composeRule.setContent {
            state =
                rememberProfileGroupPickerState(
                    appState,
                    PEER_A,
                    ProfileAccountWideGroups(),
                    project,
                )
        }
        return { state }
    }

    /** The queue owner the Members page of [GROUP] uses for the current account activation. */
    private fun rosterOwner(appState: WhiteNoiseAppState) =
        GroupRosterQueueOwner(
            ACCOUNT_REF,
            GROUP,
            appState.runtimeGeneration,
            requireNotNull(appState.accountSwitchHandoff.captureForAccount(ACCOUNT_REF)),
        )

    /** Ids of the groups the picker currently offers. */
    private fun offered(state: () -> ProfileGroupPickerState): List<String> = state().groups.map { it.group.groupIdHex }

    private companion object {
        val GROUP = "f1".repeat(32)
        val THIRD = "f2".repeat(32)
    }
}
