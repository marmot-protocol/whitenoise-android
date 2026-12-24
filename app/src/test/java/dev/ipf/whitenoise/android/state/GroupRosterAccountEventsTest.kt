package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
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
import java.util.concurrent.CopyOnWriteArrayList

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
            assertFalse(controller.removeMember(rosterTarget("carol")))
            assertEquals(BOTH_ROWS, controller.queuedRosterChanges)
            assertTrue(finish(second))
            assertEquals(BOTH_REMOVALS, nativeCalls.toList())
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
        val changes: List<Pair<Int, suspend ConversationController.() -> Boolean>> =
            listOf(
                R.string.toast_couldnt_remove_member to { removeMember(rosterTarget("carol")) },
                R.string.toast_couldnt_add_members to { inviteMembers(listOf(INVITEE)) },
                R.string.toast_couldnt_update_admin to { setMemberAdmin(rosterTarget("carol"), admin = true) },
            )
        for ((title, change) in changes) {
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

    /** Holds the removal of bob in native while the confirmed [waiting] change waits for its turn. */
    private fun withHeldRemoval(
        secondFailure: Throwable? = null,
        waiting: suspend ConversationController.() -> Boolean = { removeMember(rosterTarget("carol")) },
        block: suspend HeldRemoval.(second: Deferred<Boolean>) -> Unit,
    ) = runBlocking {
        val held = HeldRemoval(secondFailure)
        try {
            val first = async { held.controller.removeMember(rosterTarget("bob")) }
            withTimeout(TIMEOUT_MILLIS) { held.firstEntered.await() }
            val second = waitingChange(held, waiting)
            held.block(second)
            held.releaseFirst.complete(Unit)
            withTimeout(TIMEOUT_MILLIS) { first.await() }
            assertTrue(second.isCompleted)
        } finally {
            held.releaseFirst.complete(Unit)
            held.controller.onCleared()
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
                    return removals.inviteMembersWithPlan(accountRef, groupIdHex, memberRefs, initialAdminRefs)
                }

                override suspend fun acknowledgeGroupCatchingUp(
                    accountRef: String,
                    groupIdHex: String,
                ): Boolean = acknowledgements.add(groupIdHex)
            }
        val controller = readyQueuedRemovalController(AppMarmotRuntime("account-events-test", native), ROSTER)
        val appState = controller.appState.apply { replaceAccounts(accounts + stateBAccount(OTHER, OTHER)) }

        private fun refuseSecond() {
            secondFailure?.let {
                refusals += it
                throw it
            }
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
        const val SETTLE_MILLIS = 100L
        const val POLL_MILLIS = 10L
        val INVITEE = "e3".repeat(32)
        val ROSTER = listOf(ACCOUNT, "bob", "carol")
        val BOTH_REMOVALS = listOf(listOf("bob"), listOf("carol"))
        val BOTH_ROWS =
            listOf(OptimisticGroupRosterMutation.Remove("bob"), OptimisticGroupRosterMutation.Remove("carol"))
    }
}

/** Runs the steps of an account switch that touch member changes. One that does not land keeps the old account. */
internal fun WhiteNoiseAppState.switchTo(
    account: String,
    lands: Boolean = true,
) {
    val handoff = accountSession.handoff
    val request = handoff.beginRequest(account)
    clearPreviousAccountState()
    if (lands) switchMediaSessionForTest(account)
    handoff.finishRequest(request)
}

/** Leaves [account] saved and signed out, the way a finished sign-out does. */
internal fun WhiteNoiseAppState.finishSignOut(account: String) {
    clearPreviousAccountState()
    replaceAccounts(accounts.map { if (it.label == account) it.copy(signedOut = true) else it })
    forgetAccountRuntimeMirrors(account)
}

/** Removes [account], the way a finished wipe of the account in view does. */
internal fun WhiteNoiseAppState.finishWipe(account: String) {
    wipeRuntimeState()
    replaceAccounts(accounts.filterNot { it.label == account })
    forgetAccountRuntimeMirrors(account)
}

/** Advances the runtime generation as a wipe of the account in view does, putting [restored] back when it fails. */
internal fun WhiteNoiseAppState.wipeRuntimeState(restored: String? = null) {
    val step =
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("applyDestructiveWipeRuntimeState", DestructiveAccountWipeRuntimeState::class.java)
            .apply { isAccessible = true }
    val before = DestructiveAccountWipeRuntimeState(activeAccountRef, null, null, runtimeGeneration)
    val wiped = prepareDestructiveAccountWipeRuntimeState(before)
    step.invoke(this, wiped)
    if (restored != null) step.invoke(this, restoreFailedDestructiveAccountWipeRuntimeState(wiped, restored))
}

/** Puts [runtime] in place of the current one. */
internal fun WhiteNoiseAppState.replaceRuntime(runtime: AppMarmotRuntime) {
    WhiteNoiseAppState::class.java
        .getDeclaredField("marmotRuntime")
        .apply { isAccessible = true }
        .set(this, runtime)
}

/** Sets the account list as a finished sign-in, sign-out or wipe leaves it. */
internal fun WhiteNoiseAppState.replaceAccounts(accounts: List<AccountSummaryFfi>) {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setAccounts", List::class.java)
        .apply { isAccessible = true }
        .invoke(this, accounts)
}
