package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupInvitePlanControllerTest.Companion.planMember
import dev.ipf.whitenoise.android.state.GroupInvitePlanControllerTest.Companion.testPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** What an account event does to a confirmed member change that still waits behind another one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupRosterAccountEventsTest {
    /** A switch to another account must not drop a removal the user already confirmed. */
    @Test
    fun waitingRemovalIsSentForItsOwnAccountAfterASwitch() =
        withHeldRemoval { second ->
            appState.switchTo(OTHER)
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            assertNull(appState.toast)
            assertNull(appState.transientNotice)
        }

    /** An invite and an admin change wait in the same queue, so a switch keeps them too. */
    @Test
    fun waitingInviteAndAdminChangeAreSentAfterASwitch() {
        withHeldRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
            appState.switchTo(OTHER)
            assertTrue(finish(second))
            assertEquals(listOf(listOf(INVITEE)), invited.toList())
        }
        withHeldRemoval(waiting = { setMemberAdmin(rosterTarget("carol"), admin = true) }) { second ->
            appState.switchTo(OTHER)
            finish(second)
            assertEquals(listOf("carol"), promoted.toList())
        }
    }

    /** Leaving the chat closes its controller. The change is sent all the same, with or without a switch. */
    @Test
    fun waitingRemovalIsSentAfterItsChatCloses() {
        for (switchAfterwards in listOf(false, true)) {
            withHeldRemoval { second ->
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
        withHeldRemoval { second ->
            appState.switchTo(OTHER, lands = false)
            assertEquals(ACCOUNT, appState.activeAccountRef)
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
        }

    /** Creating an identity makes it the active account and leaves the first account signed in. */
    @Test
    fun waitingRemovalIsSentAfterAnIdentityIsCreated() =
        withHeldRemoval { second ->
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
        withHeldRemoval { second ->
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
        withHeldRemoval(waiting = { setMemberAdmin(carol, admin = true) }) { second ->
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
                withHeldRemoval { second ->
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
            withHeldRemoval { second ->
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
            for (completes in listOf(false, true)) {
                withHeldRemoval(waiting = change) { second ->
                    val read = holdNextRosterRead()
                    val teardown = beginTeardown()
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
            withHeldRemoval(waiting = change) { second ->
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
                withHeldRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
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
            withHeldRemoval(waiting = change) { second ->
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

    /** Another account's sign-out or wipe holds the change back while it runs, and does not drop it. */
    @Test
    fun anotherAccountsSignOutAndWipeOnlyDelayTheWaitingRemoval() {
        val endings: List<WhiteNoiseAppState.() -> Unit> = listOf({ finishSignOut(OTHER) }, { finishWipe(OTHER) })
        for (end in endings) {
            withHeldRemoval { second ->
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
        withHeldRemoval { second ->
            appState.replaceRuntime(heldRemovalRuntime(ROSTER, mutableListOf()) { nativeCalls += it })
            assertFalse(finish(second))
            assertEquals(listOf(listOf("bob")), nativeCalls.toList())
            assertNull(appState.toast)
        }

    /** The chat is out of view, so a failure after the switch says which group and which account to check. */
    @Test
    fun aFailureAfterASwitchNamesTheGroupAndItsAccount() =
        withHeldRemoval(secondFailure = IllegalStateException("synthetic")) { second ->
            appState.switchTo(OTHER)
            assertFalse(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            assertEquals(hiddenFailure(R.string.toast_couldnt_remove_member), appState.toast)
        }

    /** An invitation MDK accepts and fails at once shows nothing out of view or in a closed chat but this notice. */
    @Test
    fun anInvitePlanThatFailsOutOfViewIsReported() {
        val departures: List<HeldRemoval.() -> Unit> =
            listOf(
                { appState.switchTo(OTHER) },
                { controller.onCleared() },
                {
                    controller.onCleared()
                    appState.switchTo(OTHER)
                },
            )
        for (leave in departures) {
            withHeldRemoval(waiting = { inviteMembers(listOf(INVITEE)) }) { second ->
                failInvitePlan = true
                leave()
                assertFalse(finish(second))
                assertEquals(listOf(listOf(INVITEE)), invited.toList())
                assertEquals(hiddenFailure(R.string.toast_couldnt_add_members), appState.toast)
            }
        }
    }

    /** MDK's question cannot be asked for an account out of view, so nothing is acknowledged and nothing is sent. */
    @Test
    fun aQuestionAfterASwitchIsNeitherShownNorAcknowledged() =
        withHeldRemoval(secondFailure = MarmotKitException.GroupCatchingUp("group")) { second ->
            appState.switchTo(OTHER)
            assertFalse(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(appState.groupChangeConfirmations.pending)
            assertEquals(hiddenFailure(R.string.toast_couldnt_remove_member), appState.toast)
        }

    /** A question already open when its account leaves view closes unanswered, so a notice says the change failed. */
    @Test
    fun aSwitchWithTheQuestionOpenSendsNothingAndSaysSo() {
        for ((title, change) in EVERY_CHANGE) {
            withHeldRemoval(MarmotKitException.GroupCatchingUp("group"), change) { second ->
                val question = openQuestion()
                appState.switchTo(OTHER)
                assertFalse(finish(second))
                question.answer(proceed = true)
                assertGivenUp(title)
            }
        }
    }

    /** The user can continue and then switch while the roster is read again. That consent is never passed on. */
    @Test
    fun aSwitchWhileConsentIsRecheckedSendsNothingAndSaysSo() =
        withHeldRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
            val reading = CompletableDeferred<Unit>()
            val releaseReading = CompletableDeferred<Unit>()
            openQuestion()
            beforeSnapshot = {
                reading.complete(Unit)
                releaseReading.await()
            }
            try {
                withTimeout(TIMEOUT_MILLIS) {
                    while (!reading.isCompleted) {
                        appState.groupChangeConfirmations.pending?.answer(proceed = true)
                        delay(POLL_MILLIS)
                    }
                }
                appState.switchTo(OTHER)
            } finally {
                releaseReading.complete(Unit)
            }
            assertFalse(finish(second))
            assertGivenUp(R.string.toast_couldnt_remove_member)
        }

    /** Choosing to wait while the account is in view is the user's own answer and needs no notice. */
    @Test
    fun choosingToWaitInViewStaysQuiet() =
        withHeldRemoval(MarmotKitException.GroupCatchingUp("group")) { second ->
            openQuestion().answer(proceed = false)
            assertFalse(finish(second))
            assertEquals(1, refusals.size)
            assertEquals(0, acknowledgements.size)
            assertNull(appState.toast)
        }

    /** Holds bob's removal in native while the confirmed [waiting] change waits for its turn. No run may hang. */
    private fun withHeldRemoval(
        secondFailure: Throwable? = null,
        waiting: suspend ConversationController.() -> Boolean = { removeMember(rosterTarget("carol")) },
        block: suspend HeldRemoval.(second: Deferred<Boolean>) -> Unit,
    ) = runBlocking {
        val held = HeldRemoval(secondFailure)
        try {
            val first = async { held.controller.removeMember(rosterTarget("bob")) }
            withTimeout(BODY_TIMEOUT_MILLIS) {
                held.firstEntered.await()
                val second = waitingChange(held, waiting)
                held.block(second)
                held.releaseFirst.complete(Unit)
                first.await()
                assertTrue(second.isCompleted)
            }
        } finally {
            held.releaseFirst.complete(Unit)
            held.controller.onCleared()
            coroutineContext.cancelChildren()
        }
    }

    private fun CoroutineScope.waitingChange(
        held: HeldRemoval,
        waiting: suspend ConversationController.() -> Boolean,
    ) = async(start = CoroutineStart.UNDISPATCHED) { held.controller.waiting() }
        .also { assertFalse("the second change must wait behind the first", it.isCompleted) }

    private class HeldRemoval(
        private val secondFailure: Throwable?,
    ) {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val nativeCalls = CopyOnWriteArrayList<List<String>>()
        val invited = CopyOnWriteArrayList<List<String>>()
        val promoted = CopyOnWriteArrayList<String>()
        val acknowledgements = CopyOnWriteArrayList<String>()
        val refusals = CopyOnWriteArrayList<Throwable>()

        @Volatile var beforeSnapshot: suspend () -> Unit = {}

        /** Runs once the waiting change has reached native. */
        @Volatile var beforeSecondReply: suspend () -> Unit = {}

        @Volatile var failInvitePlan = false

        /** Bob's removal and whatever was sent after it. */
        val sentChanges get() = nativeCalls.size + invited.size + promoted.size
        private val removals =
            heldRemovalRuntime(ROSTER, invited, beforeSnapshot = { beforeSnapshot() }) { targets ->
                nativeCalls += targets
                if (firstEntered.complete(Unit)) releaseFirst.await() else refuseSecond()
            }.marmot
        private val native =
            object : MarmotInterface by removals {
                override suspend fun promoteAdminDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRef: String,
                ): GroupMutationResultFfi {
                    check(accountRef == ACCOUNT && groupIdHex == "group")
                    refuseSecond()
                    promoted += memberRef
                    return testGroupMutationResult(listOf(ACCOUNT, "carol"), listOf(ACCOUNT, "carol"), ACCOUNT, ACCOUNT)
                }

                override suspend fun inviteMembersWithPlan(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                    initialAdminRefs: List<String>,
                ): InviteMembersWithPlanResultFfi {
                    refuseSecond()
                    val result =
                        removals.inviteMembersWithPlan(accountRef, groupIdHex, memberRefs, initialAdminRefs)
                    return if (failInvitePlan) result.copy(plan = failedPlan(memberRefs.single())) else result
                }

                override suspend fun acknowledgeGroupCatchingUp(
                    accountRef: String,
                    groupIdHex: String,
                ): Boolean = acknowledgements.add(groupIdHex)
            }
        val controller = readyQueuedRemovalController(AppMarmotRuntime("account-events-test", native), ROSTER)
        val appState = controller.appState.apply { replaceAccounts(accounts + stateBAccount(OTHER, OTHER)) }

        private suspend fun refuseSecond() {
            beforeSecondReply()
            secondFailure?.let {
                refusals += it
                throw it
            }
        }

        /** Checks that neither a removal nor an admin change is accepted for carol, whose change already waits. */
        suspend fun assertPendingMemberIsLeftAlone() {
            val rows = controller.queuedRosterChanges
            assertFalse(controller.removeMember(rosterTarget("carol")))
            assertFalse(controller.setMemberAdmin(rosterTarget("carol"), admin = true))
            assertEquals(rows, controller.queuedRosterChanges)
        }

        /** Starts a sign-out of the change's account that runs until the result completes. */
        suspend fun beginTeardown(): CompletableDeferred<Unit> {
            val ended = CompletableDeferred<Unit>()
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                appState.accountSession.teardownSuppression.suppressing(ACCOUNT) { ended.await() }
            }
            return ended
        }

        /** Starts that sign-out once the waiting change is in native, and only then lets native answer. */
        suspend fun beginTeardownBeforeReply(): CompletableDeferred<Unit> {
            val sending = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            beforeSecondReply = {
                sending.complete(Unit)
                reply.await()
            }
            releaseFirst.complete(Unit)
            withTimeout(TIMEOUT_MILLIS) { sending.await() }
            return beginTeardown().also { reply.complete(Unit) }
        }

        /** Runs what the app posts to the main thread, which this test's thread stands in for. */
        suspend fun settleMain() =
            repeat(SETTLE_POLLS) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(POLL_MILLIS, TimeUnit.MILLISECONDS)
                delay(POLL_MILLIS)
            }

        private fun failedPlan(member: String) =
            testPlan(
                status = AppInvitePlanStatusFfi.FAILED,
                members =
                    listOf(
                        planMember(
                            0u,
                            member,
                            initialAdmin = false,
                            AppInvitePlanMemberStatusFfi.Failed(AppInvitePlanMemberFailureFfi.NotGroupAdmin),
                        ),
                    ),
            )

        /** Lets bob's removal return and holds the waiting change's roster read until the result completes. */
        suspend fun holdNextRosterRead(): CompletableDeferred<Unit> {
            val reading = CompletableDeferred<Unit>()
            val read = CompletableDeferred<Unit>()
            beforeSnapshot = {
                reading.complete(Unit)
                read.await()
            }
            releaseFirst.complete(Unit)
            withTimeout(TIMEOUT_MILLIS) { reading.await() }
            return read
        }

        /** Lets bob's removal return and waits until MDK's question about the second change is on screen. */
        suspend fun openQuestion(): GroupChangeConfirmation {
            releaseFirst.complete(Unit)
            return withTimeout(TIMEOUT_MILLIS) {
                while (appState.groupChangeConfirmations.pending == null) delay(POLL_MILLIS)
                checkNotNull(appState.groupChangeConfirmations.pending)
            }
        }

        /** Checks that the refused change was not tried again and that the other account shows its notice. */
        fun assertGivenUp(title: Int) {
            assertEquals(1, refusals.size)
            assertEquals(0, acknowledgements.size)
            assertNull(appState.groupChangeConfirmations.pending)
            assertEquals(hiddenFailure(title), appState.toast)
        }

        /** Lets bob's removal return and gives the waiting change's own outcome. */
        suspend fun finish(second: Deferred<Boolean>): Boolean {
            releaseFirst.complete(Unit)
            return withTimeout(TIMEOUT_MILLIS) { second.await() }
        }

        /** Checks that the change waits although its turn has come, and is sent after [ended]. */
        suspend fun assertDelayedUntil(
            second: Deferred<Boolean>,
            ended: () -> Unit,
        ) {
            releaseFirst.complete(Unit)
            delay(SETTLE_MILLIS)
            assertFalse(second.isCompleted)
            assertEquals(listOf(listOf("bob")), nativeCalls.toList())
            ended()
            Snapshot.sendApplyNotifications()
            assertTrue(withTimeout(TIMEOUT_MILLIS) { second.await() })
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
        }

        /** The notice for a change that failed while the other account is in view. */
        fun hiddenFailure(title: Int): ToastMessage {
            val names = listOf("Test Group", appState.accountDisplayNameCached(ACCOUNT))
            return ToastMessage(
                title = AppText.Resource(title),
                detail = AppText.Resource(R.string.toast_member_change_check_group, names),
            )
        }
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val OTHER = "zoe"
        const val TIMEOUT_MILLIS = 5_000L
        const val BODY_TIMEOUT_MILLIS = 30_000L
        const val SETTLE_MILLIS = 100L
        const val POLL_MILLIS = 10L
        const val SETTLE_POLLS = 10
        val INVITEE = "e3".repeat(32)
        val ROSTER = listOf(ACCOUNT, "bob", "carol")
        val BOTH_REMOVALS = listOf(listOf("bob"), listOf("carol"))

        /** Each kind of change that can wait, by the title of its failure notice. */
        val EVERY_CHANGE: Map<Int, suspend ConversationController.() -> Boolean> =
            mapOf(
                R.string.toast_couldnt_remove_member to { removeMember(rosterTarget("carol")) },
                R.string.toast_couldnt_add_members to { inviteMembers(listOf(INVITEE)) },
                R.string.toast_couldnt_update_admin to { setMemberAdmin(rosterTarget("carol"), admin = true) },
            )
        val BOTH_ROWS =
            listOf(OptimisticGroupRosterMutation.Remove("bob"), OptimisticGroupRosterMutation.Remove("carol"))
    }
}
