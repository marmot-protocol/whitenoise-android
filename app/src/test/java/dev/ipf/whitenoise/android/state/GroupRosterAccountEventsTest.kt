package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Completing it ends a teardown that a test began. */
private typealias TeardownEnd = CompletableDeferred<Unit>

/** Starts a teardown for the held removal's account and returns its completion signal. */
private typealias TeardownStarter = suspend HeldRosterRemoval.() -> TeardownEnd

/** What an account event does to a confirmed member change that still waits behind another one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupRosterAccountEventsTest {
    /** A switch to another account must not drop a removal the user already confirmed. */
    @Test
    fun waitingRemovalIsSentForItsOwnAccountAfterASwitch() =
        withHeldRosterRemoval { second ->
            appState.switchTo(OTHER)
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            assertNull(appState.toast)
            assertNull(appState.transientNotice)
        }

    /** A hidden failure for an unnamed two-member group uses the confirming account's nickname for the peer. */
    @Test
    fun hiddenFailureNoticeUsesConfirmingAccountsNicknameForUnnamedGroup() =
        runBlocking {
            val held = HeldRosterRemoval(secondFailure = IllegalStateException("synthetic"))
            val unnamed =
                ConversationController(
                    appState = held.appState,
                    initialGroup = memberAdministrationTestGroup(listOf(ACCOUNT)).copy(name = ""),
                    initialMemberSnapshot = GroupMemberSnapshot(held.controller.members.take(2)),
                    accountRefOverride = ACCOUNT,
                )
            try {
                held.appState.setContactNickname("bob", "Work Bob")
                held.appState.switchTo(OTHER)
                held.appState.setContactNickname("bob", "Personal Bob")
                val captured = held.appState.captureMemberChanges(ACCOUNT)
                val owner = GroupRosterQueueOwner(ACCOUNT, unnamed.group.groupIdHex, captured)
                unnamed.reportHiddenRosterFailure(owner, R.string.toast_couldnt_remove_member)
                val expected =
                    ToastMessage(
                        title = AppText.Resource(R.string.toast_couldnt_remove_member),
                        detail =
                            AppText.Resource(
                                R.string.toast_member_change_check_group,
                                listOf("Work Bob", held.appState.accountDisplayNameCached(ACCOUNT)),
                            ),
                    )
                assertEquals(expected, held.appState.toast)
            } finally {
                unnamed.onCleared()
                held.controller.onCleared()
            }
        }

    /** An invite and an admin change wait in the same queue, so a switch keeps them too. */
    @Test
    fun waitingInviteAndAdminChangeAreSentAfterASwitch() {
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
            appState.switchTo(OTHER)
            assertTrue(finish(second))
            assertEquals(listOf(listOf(INVITEE)), invited.toList())
        }
        withHeldRosterRemoval(waiting = { setMemberAdmin(rosterTarget("carol"), admin = true) }) { second ->
            appState.switchTo(OTHER)
            finish(second)
            assertEquals(listOf("carol"), promoted.toList())
        }
    }

    /** Leaving the chat closes its controller. The change is sent all the same, with or without a switch. */
    @Test
    fun waitingRemovalIsSentAfterItsChatCloses() {
        for (switchAfterwards in listOf(false, true)) {
            withHeldRosterRemoval { second ->
                controller.onCleared()
                if (switchAfterwards) appState.switchTo(OTHER)
                assertTrue(finish(second))
                assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            }
        }
    }

    /** A switch that fails returns to the same account with the change still waiting. */
    @Test
    fun waitingRemovalIsSentAfterAFailedSwitch() =
        withHeldRosterRemoval { second ->
            appState.switchTo(OTHER, lands = false)
            assertEquals(ACCOUNT, appState.activeAccountRef)
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
        }

    /** Creating an identity makes it the active account and leaves the first account signed in. */
    @Test
    fun waitingRemovalIsSentAfterAnIdentityIsCreated() =
        withHeldRosterRemoval { second ->
            appState.accountSession.handoff.beginRequest("created")
            appState.clearStateForCreatedIdentity("created")
            appState.replaceAccounts(appState.accounts + stateBAccount("created", "created"))
            appState.switchMediaSessionForTest("created")
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
        }

    /** The row belongs to its own account: hidden from the other one, back on return, and never queued twice. */
    @Test
    fun switchingBackShowsTheWaitingRemovalOnce() =
        withHeldRosterRemoval { second ->
            assertEquals(BOTH_ROWS, controller.queuedRosterChanges)
            appState.switchTo(OTHER)
            assertTrue(controller.queuedRosterChanges.isEmpty())
            appState.switchTo(ACCOUNT)
            assertEquals(BOTH_ROWS, controller.queuedRosterChanges)
            assertPendingMemberIsLeftAlone()
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
        }

    /** A member whose admin change waits cannot be removed or given another role before it ends. */
    @Test
    fun aSecondChangeForAPendingMemberIsRefused() {
        val carol = rosterTarget("carol")
        withHeldRosterRemoval(waiting = { setMemberAdmin(carol, admin = true) }) { second ->
            assertPendingMemberIsLeftAlone()
            assertTrue(finish(second))
            assertEquals(listOf("carol"), promoted.toList())
            assertEquals(listOf(listOf("bob")), nativeCalls.toList())
        }
    }

    /** A sign-out or wipe of the change's own account ends it, even when that account signs in again first. */
    @Test
    fun ownSignOutAndWipeDropTheWaitingRemovalForGood() {
        val endings: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ finishSignOut(ACCOUNT) }, { finishWipe(ACCOUNT) })
        for (end in endings) {
            for (signInAgain in listOf(false, true)) {
                withHeldRosterRemoval { second ->
                    val signedIn = appState.accounts
                    appState.end()
                    if (signInAgain) {
                        appState.replaceAccounts(signedIn)
                        appState.switchTo(ACCOUNT)
                    }
                    assertFalse(finish(second))
                    assertEquals(listOf(listOf("bob")), nativeCalls.toList())
                    assertNull(appState.toast)
                }
            }
        }
    }

    /** A sign-out or wipe that fails leaves the account signed in, so its change is sent once the attempt ends. */
    @Test
    fun failedSignOutAndWipeOnlyDelayTheWaitingRemoval() {
        val failures: List<Pair<WhiteNoiseAppState.(Boolean) -> Unit, WhiteNoiseAppState.() -> Unit>> =
            listOf(
                Pair({ running -> signOutInProgress = running }, {}),
                Pair({ running -> wipeInProgress = running }, { wipeRuntimeState(restored = ACCOUNT) }),
            )
        for ((mark, fail) in failures) {
            withHeldRosterRemoval { second ->
                appState.mark(true)
                appState.fail()
                assertDelayedUntil(second) { appState.mark(false) }
            }
        }
    }

    /** Its account's teardown can begin while the change reads the roster. Only a completed one drops the change. */
    @Test
    fun aTeardownDuringTheRosterReadDropsTheChangeOnlyIfItCompletes() {
        for (change in EVERY_CHANGE.values) {
            forEachTeardown { begin, completes ->
                withHeldRosterRemoval(waiting = change) { second ->
                    val read = holdNextRosterRead()
                    val teardown = begin()
                    read.complete(Unit)
                    delay(SETTLE_MILLIS)
                    assertFalse(second.isCompleted)
                    assertEquals(1, sentChanges)
                    if (completes) appState.finishSignOut(ACCOUNT)
                    teardown.complete(Unit)
                    assertEquals(!completes, finish(second))
                    assertEquals(if (completes) 1 else 2, sentChanges)
                    settleMain()
                    assertNull(appState.toast)
                }
            }
        }
    }

    /** Another account's wipe advances the runtime generation, which must not lose a change reading its roster. */
    @Test
    fun aNewGenerationDuringTheRosterReadKeepsTheChange() {
        for (change in EVERY_CHANGE.values) {
            withHeldRosterRemoval(waiting = change) { second ->
                val read = holdNextRosterRead()
                appState.switchTo(OTHER)
                appState.finishWipe(OTHER)
                read.complete(Unit)
                assertTrue(finish(second))
                assertEquals(2, sentChanges)
                assertNull(appState.toast)
            }
        }
    }

    /** A change that fails during its account's teardown is reported if that is refused, not if it completes. */
    @Test
    fun aFailureDuringATeardownIsReportedOnceThatIsRefused() {
        for ((title, change) in EVERY_CHANGE) {
            for (completes in listOf(false, true)) {
                withHeldRosterRemoval(IllegalStateException("synthetic"), change) { second ->
                    val teardown = beginTeardownBeforeReply()
                    assertFalse(finish(second))
                    settleMain()
                    assertNull(appState.toast)
                    if (completes) appState.finishSignOut(ACCOUNT)
                    teardown.complete(Unit)
                    settleMain()
                    assertEquals(1, refusals.size)
                    assertEquals(if (completes) null else hiddenFailure(title), appState.toast)
                }
            }
        }
    }

    /** A change that MDK confirmed during its account's teardown was made, so it is never reported as failed. */
    @Test
    fun aSuccessDuringATeardownThatIsRefusedIsNotReportedAsAFailure() {
        for (change in EVERY_CHANGE.values) {
            withHeldRosterRemoval(waiting = change) { second ->
                val teardown = beginTeardownBeforeReply()
                finish(second)
                settleMain()
                assertNull(appState.toast)
                teardown.complete(Unit)
                settleMain()
                assertEquals(2, sentChanges)
                assertNull(appState.toast)
            }
        }
    }

    /** A change whose completion MDK does not know is reported once if its account's teardown is refused. */
    @Test
    fun anUnknownCompletionDuringATeardownIsReportedOnceThatIsRefused() {
        val titles = listOf(R.string.toast_couldnt_remove_member, R.string.toast_couldnt_update_admin)
        for (title in titles) {
            for (completes in listOf(false, true)) {
                withHeldRosterRemoval(waiting = EVERY_CHANGE.getValue(title)) { second ->
                    secondDisposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                    val teardown = beginTeardownBeforeReply()
                    assertFalse(finish(second))
                    settleMain()
                    assertNull(appState.toast)
                    if (completes) appState.finishSignOut(ACCOUNT)
                    teardown.complete(Unit)
                    settleMain()
                    assertEquals(2, sentChanges)
                    assertEquals(if (completes) null else hiddenFailure(title), appState.toast)
                    appState.clearToast()
                    settleMain()
                    assertNull(appState.toast)
                }
            }
        }
    }

    /** A confirmed admin change is not reported as failed when a teardown stops the roster read that follows it. */
    @Test
    fun aTeardownDuringTheReadbackOfAConfirmedAdminChangeStaysQuiet() =
        withHeldRosterRemoval(waiting = { setMemberAdmin(rosterTarget("carol"), admin = true) }) { second ->
            val reading = CompletableDeferred<Unit>()
            val read = CompletableDeferred<Unit>()
            promotedAdmins = listOf(ACCOUNT)
            beforeSecondReply = {
                beforeSnapshot = {
                    reading.complete(Unit)
                    read.await()
                }
            }
            releaseFirst.complete(Unit)
            withTimeout(TIMEOUT_MILLIS) { reading.await() }
            val teardown = beginTeardown()
            read.complete(Unit)
            finish(second)
            settleMain()
            assertNull(appState.toast)
            teardown.complete(Unit)
            settleMain()
            assertEquals(listOf("carol"), promoted.toList())
            assertNull(appState.toast)
        }

    /** Another account's sign-out or wipe holds the change back while it runs, and does not drop it. */
    @Test
    fun anotherAccountsSignOutAndWipeOnlyDelayTheWaitingRemoval() {
        val endings: List<WhiteNoiseAppState.() -> Unit> = listOf({ finishSignOut(OTHER) }, { finishWipe(OTHER) })
        for (end in endings) {
            withHeldRosterRemoval { second ->
                appState.switchTo(OTHER)
                appState.signOutInProgress = true
                assertDelayedUntil(second) {
                    appState.end()
                    appState.signOutInProgress = false
                }
            }
        }
    }

    /** A change confirmed for one runtime is never sent through the one that replaces it. */
    @Test
    fun aReplacedRuntimeDropsTheWaitingRemoval() =
        withHeldRosterRemoval { second ->
            appState.replaceRuntime(heldRemovalRuntime(ROSTER, mutableListOf()) { nativeCalls += it })
            assertFalse(finish(second))
            assertEquals(listOf(listOf("bob")), nativeCalls.toList())
            assertNull(appState.toast)
        }

    /** The chat is out of view, so a failure after the switch says which group and which account to check. */
    @Test
    fun aFailureAfterASwitchNamesTheGroupAndItsAccount() =
        withHeldRosterRemoval(secondFailure = IllegalStateException("synthetic")) { second ->
            appState.switchTo(OTHER)
            assertFalse(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            assertEquals(hiddenFailure(R.string.toast_couldnt_remove_member), appState.toast)
        }

    /** An invitation MDK accepts and fails at once shows nothing out of view or in a closed chat but this notice. */
    @Test
    fun anInvitePlanThatFailsOutOfViewIsReported() {
        val departures: List<HeldRosterRemoval.() -> Unit> =
            listOf(
                { appState.switchTo(OTHER) },
                { controller.onCleared() },
                {
                    controller.onCleared()
                    appState.switchTo(OTHER)
                },
            )
        for (leave in departures) {
            withHeldRosterRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
                failInvitePlan = true
                leave()
                assertFalse(finish(second))
                assertEquals(listOf(listOf(INVITEE)), invited.toList())
                assertEquals(hiddenFailure(R.string.toast_couldnt_add_members), appState.toast)
            }
        }
    }

    /**
     * Pressing Back clears open conversation route ownership while the outgoing controller is still mounted during
     * exit motion; a failed invite plan returning in that interval must surface the group-and-account snackbar instead
     * of a chat-scoped notice the chat list cannot show.
     */
    @Test
    fun anInvitePlanThatFailsAfterBackWithMountedControllerIsReportedAppWide() =
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
            appState.conversationControllers.setOpenConversationRoute(ACCOUNT, controller.group.groupIdHex)
            failInvitePlan = true
            appState.conversationControllers.setOpenConversationRoute(null, null)
            assertFalse(finish(second))
            assertEquals(listOf(listOf(INVITEE)), invited.toList())
            assertEquals(hiddenFailure(R.string.toast_couldnt_add_members), appState.toast)
            assertEquals(
                "failed invite must not publish a chat-scoped notice after Back",
                TransientNoticeKind.Confirmation,
                appState.transientNotice?.kind,
            )
        }

    /** Reopening the same chat before a failed invite plan returns routes the notice to that open chat. */
    @Test
    fun anInvitePlanThatFailsAfterReopeningSameChatReportsInChat() =
        withHeldRosterRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
            val groupIdHex = controller.group.groupIdHex
            appState.conversationControllers.setOpenConversationRoute(ACCOUNT, groupIdHex)
            failInvitePlan = true
            appState.conversationControllers.setOpenConversationRoute(null, null)
            controller.onCleared()
            appState.conversationControllers.setOpenConversationRoute(ACCOUNT, groupIdHex)
            assertFalse(finish(second))
            assertEquals(listOf(listOf(INVITEE)), invited.toList())
            assertEquals(ConversationNoticeDestination(ACCOUNT, groupIdHex), appState.transientNotice?.conversation)
            assertNull(appState.toast)
        }

    /** Only the account that requested the change can answer its question. */
    @Test
    fun aQuestionAfterASwitchWaitsForItsOwner() =
        withHeldRosterRemoval(secondFailure = MarmotKitException.GroupCatchingUp("group")) { second ->
            appState.switchTo(OTHER)
            releaseFirst.complete(Unit)
            withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) {
                while (refusals.isEmpty()) delay(HELD_ROSTER_POLL_MILLIS)
            }
            settleMain()
            assertFalse(second.isCompleted)
            assertEquals(0, acknowledgements.size)
            assertNull(appState.groupChangeConfirmations.pending)
            appState.switchTo(ACCOUNT)
            openQuestion().answer(proceed = true)
            assertTrue(finish(second))
            assertEquals(1, secondAccepted)
        }

    /** A stale answer cannot approve a change after a switch. */
    @Test
    fun aSwitchWithTheQuestionOpenNeedsAFreshAnswer() {
        for (change in EVERY_CHANGE.values) {
            withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                val question = openQuestion()
                appState.switchTo(OTHER)
                awaitQuestionClosed()
                question.answer(proceed = true)
                settleMain()
                assertFalse(second.isCompleted)
                assertEquals(0, acknowledgements.size)
                appState.switchTo(ACCOUNT)
                openQuestion().answer(proceed = true)
                assertTrue(finish(second))
                assertEquals(1, secondAccepted)
                assertEquals(1, refusals.size)
                assertEquals(1, acknowledgements.size)
            }
        }
    }

    /** Both waiting for the question and waiting after a stale answer stop on a completed teardown. */
    @Test
    fun teardownWhileWaitingForTheOwnerDropsOnlyCompletedDepartures() {
        for (afterAnswer in listOf(false, true)) {
            forEachTeardown { begin, completes ->
                verifyInterruptedRosterTeardown(afterAnswer, begin, completes)
            }
        }
    }

    /** A teardown closes an open question. If it is refused the change is asked about again and made once. */
    @Test
    fun aTeardownWithTheQuestionOpenAsksAgainOnlyIfItIsRefused() {
        for (change in EVERY_CHANGE.values) {
            forEachTeardown { begin, completes ->
                withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                    val question = openQuestion()
                    val teardown = begin()
                    awaitQuestionClosed()
                    question.answer(proceed = true)
                    assertPausedThenMadeOnceUnless(completes, second, teardown)
                }
            }
        }
    }

    /** After a refused teardown the roster is read again. If that read fails, the notice asks to try again. */
    @Test
    fun anInvitationWhoseRosterCannotBeReadAfterATeardownAsksToTryAgain() {
        val invite = EVERY_CHANGE.getValue(R.string.toast_couldnt_add_members)
        for (flag in listOf(null) + TEARDOWN_FLAGS) {
            withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), invite) { second ->
                openQuestion()
                val teardown =
                    flag?.let { appState.holdTeardownFlag(CoroutineScope(currentCoroutineContext()), it) }
                        ?: beginTeardown()
                awaitQuestionClosed()
                beforeSnapshot = { error("roster unavailable") }
                teardown.complete(Unit)
                assertFalse(finish(second))
                settleMain()
                assertEquals(1, refusals.size)
                assertEquals(0, secondAccepted)
                assertEquals(emptyList<List<String>>(), invited.toList())
                val tryAgain = AppText.Resource(R.string.error_try_again)
                assertEquals(tryAgain, controller.lastMutationError?.message)
                assertTrue("GROUP_INVITE_MEMBER" in controller.lastMutationError?.report.orEmpty())
                assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), appState.toast?.title)
                assertEquals(tryAgain, appState.toast?.detail)
            }
        }
    }

    /** MDK can also raise its question during a wipe that has already left the account. It is asked after a refusal. */
    @Test
    fun aQuestionDuringAWipeIsAskedAfterItOnlyIfItIsRefused() {
        for (change in EVERY_CHANGE.values) {
            for (completes in listOf(false, true)) {
                withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                    val teardown =
                        beginTeardownBeforeReply {
                            appState.holdTeardownFlag(CoroutineScope(currentCoroutineContext())) { running ->
                                wipeInProgress = running
                                when {
                                    running -> wipeRuntimeState()
                                    !completes -> wipeRuntimeState(ACCOUNT)
                                }
                            }
                        }
                    assertPausedThenMadeOnceUnless(completes, second, teardown)
                }
            }
        }
    }

    /** The user can continue just before a teardown begins. That consent is not used either. */
    @Test
    fun aTeardownWhileConsentIsRecheckedAsksAgainOnlyIfItIsRefused() {
        for (change in EVERY_CHANGE.values) {
            forEachTeardown { begin, completes ->
                withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                    val releaseReading = continueUntilRosterRead()
                    val teardown = begin()
                    beforeSnapshot = {}
                    releaseReading.complete(Unit)
                    assertPausedThenMadeOnceUnless(completes, second, teardown)
                }
            }
        }
    }

    /** The user can continue and then switch while the roster is read again. That consent is never passed on. */
    @Test
    fun aSwitchWhileConsentIsRecheckedRequiresANewAnswer() =
        withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
            val releaseReading = continueUntilRosterRead()
            appState.switchTo(OTHER)
            releaseReading.complete(Unit)
            settleMain()
            assertEquals(1, refusals.size)
            assertEquals(0, acknowledgements.size)
            assertFalse(second.isCompleted)
            beforeSnapshot = {}
            appState.switchTo(ACCOUNT)
            assertAskedAgainThenMadeOnce(second)
        }

    /** A departure can start and end during that read. The account is back, so the change is asked about again. */
    @Test
    fun aDepartureThatEndsWhileConsentIsRecheckedAsksAgain() {
        for (change in EVERY_CHANGE.values) {
            for (depart in PASSING_DEPARTURES) {
                withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                    val releaseReading = continueUntilRosterRead()
                    appState.depart(ACCOUNT, OTHER)
                    beforeSnapshot = {}
                    releaseReading.complete(Unit)
                    assertAskedAgainThenMadeOnce(second)
                }
            }
        }
    }

    /** A closed chat no longer shows its group, so a failure names it although its account is in view. */
    @Test
    fun aFailureAfterItsChatClosesNamesTheGroup() {
        for ((title, change) in EVERY_CHANGE) {
            withHeldRosterRemoval(IllegalStateException("synthetic"), change) { second ->
                controller.onCleared()
                assertFalse(finish(second))
                assertEquals(1, refusals.size)
                assertEquals(hiddenFailure(title), appState.toast)
            }
        }
    }

    /** Opening the same chat again puts the group back on screen, where the failure needs no name. */
    @Test
    fun aFailureWithTheSameChatOpenAgainIsReportedThere() =
        withHeldRosterRemoval(IllegalStateException("synthetic")) { second ->
            controller.onCleared()
            val reopened = ConversationController(appState, controller.group)
            appState.attachConversationController(reopened)
            try {
                assertFalse(finish(second))
                assertEquals(AppText.Resource(R.string.toast_couldnt_remove_member), appState.toast?.title)
                assertEquals(AppText.Resource(R.string.error_try_again), appState.toast?.detail)
            } finally {
                appState.detachConversationController(reopened)
                reopened.onCleared()
            }
        }

    /** A refused wipe leaves the open chat with an older runtime generation. Waiting is still the user's own answer. */
    @Test
    fun choosingToWaitAfterARefusedWipeStaysQuiet() {
        for (change in EVERY_CHANGE.values) {
            withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                openQuestion()
                appState.wipeInProgress = true
                awaitQuestionClosed()
                appState.wipeRuntimeState(restored = ACCOUNT)
                appState.wipeInProgress = false
                Snapshot.sendApplyNotifications()
                openQuestion().answer(proceed = false)
                assertFalse(finish(second))
                assertEquals(2, refusals.size)
                assertEquals(0, acknowledgements.size)
                assertNull(appState.toast)
            }
        }
    }

    /** Switching away right after choosing to wait does not turn that choice into a failure. */
    @Test
    fun aSwitchAfterChoosingToWaitStaysQuiet() {
        for (change in EVERY_CHANGE.values) {
            withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                openQuestion().answer(proceed = false)
                appState.switchTo(OTHER)
                assertFalse(finish(second))
                assertEquals(1, refusals.size)
                assertNull(appState.toast)
            }
        }
    }

    /**
     * The app rechecks an open question from time to time. A recheck that is due when the user chooses to wait runs
     * before that answer is processed, and must not turn it into a question the switch or teardown took away.
     */
    @Test
    fun aRecheckThatIsDueWhenTheUserChoosesToWaitKeepsThatAnswer() {
        for (change in EVERY_CHANGE.values) {
            for (depart in DEPARTURES_AFTER_WAIT) {
                withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                    val question = openQuestion()
                    // Blocks this thread, which stands in for a busy main thread, until the recheck waits in its queue.
                    Thread.sleep(2 * GROUP_CHANGE_RECHECK_MILLIS)
                    question.answer(proceed = false)
                    appState.depart()
                    assertFalse(finish(second))
                    assertEquals(1, refusals.size)
                    assertEquals(0, acknowledgements.size)
                    assertNull(appState.toast)
                }
            }
        }
    }

    /** Choosing to wait while the account is in view is the user's own answer and needs no notice. */
    @Test
    fun choosingToWaitInViewStaysQuiet() =
        withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
            openQuestion().answer(proceed = false)
            assertFalse(finish(second))
            assertEquals(1, refusals.size)
            assertEquals(0, acknowledgements.size)
            assertNull(appState.toast)
        }

    /** Runs [block] for each way a teardown shows that it runs, once refused and once completed. */
    private fun forEachTeardown(block: (begin: TeardownStarter, completes: Boolean) -> Unit) {
        for (completes in listOf(false, true)) {
            block({ beginTeardown() }, completes)
            for (flag in TEARDOWN_FLAGS) {
                block({ appState.holdTeardownFlag(CoroutineScope(currentCoroutineContext()), flag) }, completes)
            }
        }
    }

    private companion object {
        const val ACCOUNT = HELD_ROSTER_ACCOUNT
        const val OTHER = HELD_ROSTER_OTHER
        const val TIMEOUT_MILLIS = HELD_ROSTER_TIMEOUT_MILLIS
        const val SETTLE_MILLIS = HELD_ROSTER_SETTLE_MILLIS
        val INVITEE = HELD_ROSTER_INVITEE
        val ROSTER = HELD_ROSTER_MEMBERS
        val BOTH_REMOVALS = HELD_ROSTER_BOTH_REMOVALS

        /** Each kind of change that can wait, by the title of its failure notice. */
        val EVERY_CHANGE: Map<Int, suspend ConversationController.() -> Boolean> =
            mapOf(
                R.string.toast_couldnt_remove_member to { removeMember(rosterTarget("carol")) },
                R.string.toast_couldnt_add_members to { inviteMembers(listOf(INVITEE)) },
                R.string.toast_couldnt_update_admin to { setMemberAdmin(rosterTarget("carol"), admin = true) },
            )

        /** What can happen right after the user chooses to wait: a switch, and a wipe that begins. */
        val DEPARTURES_AFTER_WAIT: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ switchTo(OTHER) }, { wipeInProgress = true })
        val BOTH_ROWS =
            listOf(OptimisticGroupRosterMutation.Remove("bob"), OptimisticGroupRosterMutation.Remove("carol"))
    }
}

/** Exercise both owner waits without switching back until a refused teardown has finished. */
private fun verifyInterruptedRosterTeardown(
    afterAnswer: Boolean,
    begin: TeardownStarter,
    completes: Boolean,
) {
    withHeldRosterRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
        val reading = if (afterAnswer) continueUntilRosterRead() else null
        if (!afterAnswer) openQuestion()
        appState.switchTo(HELD_ROSTER_OTHER)
        beforeSnapshot = {}
        reading?.complete(Unit)
        awaitQuestionClosed()
        settleMain()
        val teardown = begin()
        settleMain()
        assertFalse(second.isCompleted)
        assertEquals(1, refusals.size)
        if (completes) appState.finishSignOut(HELD_ROSTER_ACCOUNT)
        teardown.complete(Unit)
        if (!completes) {
            settleMain()
            assertEquals(1, refusals.size)
            assertFalse(second.isCompleted)
            appState.switchTo(HELD_ROSTER_ACCOUNT)
            openQuestion().answer(proceed = true)
        }
        assertEquals(!completes, finish(second))
        settleMain()
        assertEquals(if (completes) 0 else 1, secondAccepted)
        assertEquals(secondAccepted, acknowledgements.size)
        assertNull(appState.groupChangeConfirmations.pending)
        assertNull(appState.toast)
    }
}
