package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers open Members/Details route ownership and confirmation-dismissal edges during account switches and wipes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupRosterRouteOwnershipTest {
    /**
     * Opening Details or Members clears notification suppression (because the timeline is hidden) while keeping the
     * selected conversation route open; failed removals keep their specific in-conversation error rather than falling
     * back to the generic out-of-view snackbar.
     */
    @Test
    fun openMembersPageKeepsInConversationFailureWhenTimelineNotificationOwnershipClears() =
        withHeldRosterRemoval(secondFailure = IllegalStateException("synthetic")) { second ->
            val groupIdHex = controller.group.groupIdHex
            appState.setActiveConversationFromUi(HELD_ROSTER_ACCOUNT, groupIdHex, dismissOpened = false)
            appState.conversationControllers.setOpenConversationRoute(HELD_ROSTER_ACCOUNT, groupIdHex)
            appState.clearActiveConversation()
            assertFalse(finish(second))
            assertEquals(HELD_ROSTER_BOTH_REMOVALS, nativeCalls.toList())
            assertTrue(
                "Members page must keep normal failure feedback instead of the hidden-chat snackbar",
                appState.toast != hiddenFailure(R.string.toast_couldnt_remove_member),
            )
            assertTrue(
                "Members page must set lastMutationError for the inline banner",
                controller.lastMutationError != null,
            )
        }

    /**
     * Add members returns to Members while timeline notification ownership is cleared; a failed invite plan stays
     * scoped to the open conversation rather than surfacing the hidden-chat snackbar.
     */
    @Test
    fun openMembersPageKeepsInvitePlanFailureInConversationWhenNotificationOwnershipClears() =
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(HELD_ROSTER_INVITEE)) }) { second ->
            val groupIdHex = controller.group.groupIdHex
            appState.setActiveConversationFromUi(HELD_ROSTER_ACCOUNT, groupIdHex, dismissOpened = false)
            appState.conversationControllers.setOpenConversationRoute(HELD_ROSTER_ACCOUNT, groupIdHex)
            appState.clearActiveConversation()
            failInvitePlan = true
            assertFalse(finish(second))
            assertEquals(listOf(listOf(HELD_ROSTER_INVITEE)), invited.toList())
            assertEquals(
                ConversationNoticeDestination(HELD_ROSTER_ACCOUNT, groupIdHex),
                appState.transientNotice?.conversation,
            )
            assertNull(appState.toast)
        }

    /** Dismissing a default runGroupChange question during a starting switch withdraws it even if the switch fails. */
    @Test
    fun dismissingNonMemberQuestionDuringStartingSwitchWithdrawsIt() =
        withHeldRosterRemoval { second ->
            MountedQuestions(appState).use { screen ->
                val call =
                    CoroutineScope(currentCoroutineContext()).async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            appState.runGroupChange(HELD_ROSTER_ACCOUNT, controller.group.groupIdHex) {
                                throw MarmotKitException.GroupCatchingUp(controller.group.groupIdHex)
                            }
                        }
                    }
                assertTrue(finish(second))
                openQuestion()
                val wait = screen.awaitButton(R.string.group_change_wait)
                val switchToken = appState.accountSession.handoff.beginRequest(HELD_ROSTER_OTHER)
                wait()
                Snapshot.sendApplyNotifications()
                screen.drawFrame()
                awaitQuestionClosed()
                appState.accountSession.handoff.finishRequest(switchToken)
                assertTrue(call.await().exceptionOrNull() is GroupChangeDeclinedException)
                assertNull(appState.groupChangeConfirmations.pending)
            }
        }

    /** When an unlink wipe starts with a question open, Wait and Back are ignored and a refused wipe reopens it. */
    @Test
    fun wipeStartingWithQuestionOpenIgnoresWaitAndBackAndReopensOnRefusal() =
        withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
            MountedQuestions(appState).use { screen ->
                openQuestion()
                val wait = screen.awaitButton(R.string.group_change_wait)
                val teardown =
                    appState.holdTeardownFlag(CoroutineScope(currentCoroutineContext())) { running ->
                        wipeInProgress = running
                    }
                wait()
                screen.pressBack()
                awaitQuestionClosed()
                teardown.complete(Unit)
                openQuestion().answer(proceed = true)
                assertTrue("Wait/Back during teardown must not settle the question", finish(second))
            }
        }

    /** An unconfirmed Members invite returning COMPLETION_UNKNOWN out of view reports one named hidden failure. */
    @Test
    fun unconfirmedMembersInviteAfterChatCloseReportsHiddenFailureOnce() =
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(HELD_ROSTER_INVITEE)) }) { second ->
            secondDisposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
            appState.conversationControllers.setOpenConversationRoute(null, null)
            assertTrue(finish(second))
            assertEquals(listOf(listOf(HELD_ROSTER_INVITEE)), invited.toList())
            assertEquals(hiddenFailure(R.string.toast_couldnt_add_members), appState.toast)
        }

    /** A completed already-member invite plan without a send summary shows no failure notice out of view. */
    @Test
    fun completedInvitePlanWithoutSummaryOutOfViewShowsNoHiddenFailure() =
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(HELD_ROSTER_INVITEE)) }) { second ->
            completedInviteWithoutSummary = true
            appState.conversationControllers.setOpenConversationRoute(null, null)
            assertTrue(finish(second))
            assertEquals(listOf(listOf(HELD_ROSTER_INVITEE)), invited.toList())
            assertNull(appState.toast)
        }

    /** Unlinking the device with automatic wipe off retires held member changes with no late native call or notice. */
    @Test
    fun deviceUnlinkWithoutAutomaticWipeDropsQueuedMemberChanges() =
        withHeldRosterRemoval { second ->
            appState.wipeWhenUnlinked = false
            val copy = appState.accountSession.copyLifetimes.capture(HELD_ROSTER_ACCOUNT)
            appState.presentDeviceUnlinked(HELD_ROSTER_ACCOUNT, copy)
            assertFalse(finish(second))
            assertEquals(listOf(listOf("bob")), nativeCalls.toList())
            assertTrue(
                "unlink must not show a member-change failure notice",
                appState.toast?.title != AppText.Resource(R.string.toast_couldnt_remove_member),
            )
        }

    /** Wait tapped on a stale dialog after A -> B -> A withdraws instead of dropping, while pre-switch Wait stands. */
    @Test
    fun staleConsentDialogDismissedAfterRoundTripSwitchIsWithdrawnWhilePreSwitchWaitStands() {
        withHeldRosterRemoval { second ->
            MountedQuestions(appState).use { screen ->
                val call =
                    CoroutineScope(currentCoroutineContext()).async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            appState.runGroupChange(HELD_ROSTER_ACCOUNT, controller.group.groupIdHex) {
                                throw MarmotKitException.GroupCatchingUp(controller.group.groupIdHex)
                            }
                        }
                    }
                assertTrue(finish(second))
                openQuestion()
                val wait = screen.awaitButton(R.string.group_change_wait)
                // Round-trip switch A -> B -> A advances switchGeneration while A is active again.
                appState.switchTo(HELD_ROSTER_OTHER)
                appState.switchTo(HELD_ROSTER_ACCOUNT)
                wait()
                Snapshot.sendApplyNotifications()
                screen.drawFrame()
                awaitQuestionClosed()
                val declined = call.await().exceptionOrNull() as? GroupChangeDeclinedException
                assertTrue("stale dialog Wait after A->B->A must withdraw", declined?.withdrawn == true)
            }
        }
        withHeldRosterRemoval { second ->
            MountedQuestions(appState).use { screen ->
                val call =
                    CoroutineScope(currentCoroutineContext()).async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            appState.runGroupChange(HELD_ROSTER_ACCOUNT, controller.group.groupIdHex) {
                                throw MarmotKitException.GroupCatchingUp(controller.group.groupIdHex)
                            }
                        }
                    }
                assertTrue(finish(second))
                openQuestion()
                val wait = screen.awaitButton(R.string.group_change_wait)
                wait()
                Snapshot.sendApplyNotifications()
                screen.drawFrame()
                awaitQuestionClosed()
                val declined = call.await().exceptionOrNull() as? GroupChangeDeclinedException
                assertTrue("Wait tapped before any switch must count as Wait", declined != null && !declined.withdrawn)
            }
        }
    }
}
