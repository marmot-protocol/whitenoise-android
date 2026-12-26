package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What an account event does to a change confirmed from a profile while it waits for its group's commit lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileGroupChangeAccountEventsTest {
    /** A switch hides the change and sends it for the account that confirmed it, without a notice there. */
    @Test
    fun waitingChangeIsSentForItsOwnAccountAfterASwitch() =
        forEachChange {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertNull(state.toast)
            assertNull(state.transientNotice)
        }

    /** A switch that fails returns to the same account, which still sends the change. */
    @Test
    fun waitingChangeIsSentAfterAFailedSwitch() =
        forEachChange {
            state.switchTo(OTHER, lands = false)
            finish()
            assertEquals(allSent, sent.toList())
        }

    /** Creating an identity makes it the active account and leaves the first account signed in. */
    @Test
    fun waitingChangeIsSentAfterAnIdentityIsCreated() =
        forEachChange {
            state.accountSession.handoff.beginRequest("created")
            state.clearStateForCreatedIdentity("created")
            state.switchMediaSessionForTest("created")
            finish()
            assertEquals(allSent, sent.toList())
        }

    /** A sign-out or wipe of the change's own account ends it, even when that account signs in again first. */
    @Test
    fun ownSignOutAndWipeDropTheWaitingChangeForGood() {
        val endings: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ finishSignOut(ACCOUNT) }, { finishWipe(ACCOUNT) })
        for (end in endings) {
            for (signInAgain in listOf(false, true)) {
                forEachChange {
                    val signedIn = state.accounts
                    state.end()
                    if (signInAgain) {
                        state.replaceAccounts(signedIn)
                        state.switchTo(ACCOUNT)
                    }
                    finish()
                    assertTrue(sent.isEmpty())
                    assertNull(state.profileGroupInvites.state.value)
                    assertNull(state.toast)
                }
            }
        }
    }

    /** A sign-out or wipe that is still running, whoever it is for, holds the change back and does not drop it. */
    @Test
    fun aRunningSignOutOrWipeOnlyDelaysTheWaitingChange() {
        val attempts: List<WhiteNoiseAppState.() -> Unit> =
            listOf(
                {},
                { wipeRuntimeState(restored = ACCOUNT) },
                {
                    switchTo(OTHER)
                    finishSignOut(OTHER)
                },
                {
                    switchTo(OTHER)
                    finishWipe(OTHER)
                },
            )
        for (attempt in attempts) {
            forEachChange {
                state.wipeInProgress = true
                state.attempt()
                release.complete(Unit)
                settle()
                assertTrue(sent.isEmpty())
                state.wipeInProgress = false
                finish()
                assertEquals(allSent, sent.toList())
            }
        }
    }

    /** Its own account's teardown can begin just before the change is sent. Only a completed one drops it. */
    @Test
    fun ownTeardownDropsTheChangeOnlyIfItCompletes() {
        for (completes in listOf(false, true)) {
            forEachChange {
                val teardown = beginTeardown()
                release.complete(Unit)
                settle()
                assertTrue(sent.isEmpty())
                if (completes) state.finishSignOut(ACCOUNT)
                teardown.complete(Unit)
                finish()
                assertEquals(if (completes) emptyList() else allSent, sent.toList())
                assertNull(state.toast)
            }
        }
    }

    /** A teardown closes an open question and sends nothing. If it is refused the change is asked about again. */
    @Test
    fun aTeardownWithTheQuestionOpenAsksAgainOnlyIfItIsRefused() {
        val teardowns: List<Waiting.() -> CompletableDeferred<Unit>> =
            listOf<Waiting.() -> CompletableDeferred<Unit>>({ beginTeardown() }) +
                TEARDOWN_FLAGS.map { flag -> { holdTeardownFlag(flag) } }
        for (begin in teardowns) {
            for (completes in listOf(false, true)) {
                forEachChange(MarmotKitException.GroupCatchingUp(GROUP_A)) {
                    openQuestion()
                    val teardown = begin()
                    awaitIdle { state.groupChangeConfirmations.pending == null }
                    settle()
                    assertEquals(listOf(ACCOUNT to GROUP_A), sent.toList())
                    if (completes) state.finishSignOut(ACCOUNT)
                    teardown.complete(Unit)
                    if (!completes) {
                        val again = openQuestion()
                        failure = null
                        again.answer(proceed = true)
                    }
                    finish()
                    val attempts = List(if (completes) 1 else 2) { ACCOUNT to GROUP_A }
                    assertEquals(if (completes) attempts else attempts + allSent, sent.toList())
                    assertEquals(if (completes) 0 else 1, acknowledgements.size)
                    assertNull(state.groupChangeConfirmations.pending)
                    assertNull(state.toast)
                }
            }
        }
    }

    /** A change that fails during its account's teardown is reported if that is refused, not if it completes. */
    @Test
    fun aFailureDuringATeardownIsReportedOnceThatIsRefused() {
        for (completes in listOf(false, true)) {
            withWaiting(Change.Promote, IllegalStateException("synthetic")) {
                var teardown: CompletableDeferred<Unit>? = null
                onSent = { teardown = teardown ?: beginTeardown() }
                finish()
                assertNull(state.toast)
                if (completes) state.finishSignOut(ACCOUNT)
                checkNotNull(teardown).complete(Unit)
                settle()
                assertEquals(allSent, sent.toList())
                assertEquals(if (completes) null else hiddenFailure(), state.toast)
            }
        }
    }

    /** A promotion whose completion MDK does not know is reported once if its account's teardown is refused. */
    @Test
    fun anUnknownPromotionDuringATeardownIsReportedOnceThatIsRefused() {
        for (completes in listOf(false, true)) {
            withWaiting(Change.Promote, failure = null) {
                var teardown: CompletableDeferred<Unit>? = null
                disposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                onSent = { teardown = teardown ?: beginTeardown() }
                finish()
                assertNull(state.toast)
                if (completes) state.finishSignOut(ACCOUNT)
                checkNotNull(teardown).complete(Unit)
                settle()
                assertEquals(allSent, sent.toList())
                assertEquals(if (completes) null else hiddenFailure(), state.toast)
            }
        }
    }

    /** A change confirmed for one runtime is never sent through the one that replaces it. */
    @Test
    fun aReplacedRuntimeDropsTheWaitingChange() =
        forEachChange {
            state.replaceRuntime(AppMarmotRuntime("replacement", native()))
            finish()
            assertTrue(sent.isEmpty())
            assertNull(state.profileGroupInvites.state.value)
            assertNull(state.toast)
        }

    /** Its account is out of view, so a failure after the switch says which group and which account to check. */
    @Test
    fun aFailureAfterASwitchNamesTheGroupAndItsAccount() =
        forEachChange(failure = IllegalStateException("synthetic")) {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(hiddenFailure(), state.toast)
        }

    /** The account leaves view a moment after a switch begins, so a failure then already names group and account. */
    @Test
    fun aFailureWhileASwitchIsStartingNamesTheGroupAndItsAccount() =
        forEachChange(failure = IllegalStateException("synthetic")) {
            state.accountSession.handoff.beginRequest(OTHER)
            finish()
            assertEquals(ACCOUNT, state.activeAccountRef)
            assertEquals(allSent, sent.toList())
            assertEquals(hiddenFailure(), state.toast)
        }

    /** MDK's question cannot be asked for an account out of view, so nothing is acknowledged and nothing is sent. */
    @Test
    fun aQuestionAfterASwitchIsNeitherShownNorAcknowledged() =
        forEachChange(failure = MarmotKitException.GroupCatchingUp(GROUP_A)) {
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.groupChangeConfirmations.pending)
            assertEquals(hiddenFailure(), state.toast)
        }

    /** A question already open closes unanswered as soon as a switch begins, so a notice says the promotion failed. */
    @Test
    fun aSwitchWithTheQuestionOpenSendsNoPromotionAndSaysSo() {
        val switches: List<WhiteNoiseAppState.() -> Unit> =
            listOf({ switchTo(OTHER) }, { accountSession.handoff.beginRequest(OTHER) })
        for (switch in switches) {
            withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
                val question = openQuestion()
                state.switch()
                finish()
                question.answer(proceed = true)
                assertEquals(allSent, sent.toList())
                assertEquals(0, acknowledgements.size)
                assertNull(state.groupChangeConfirmations.pending)
                assertEquals(hiddenFailure(), state.toast)
            }
        }
    }

    /** An answer waiting for the group's lock is not used once its account has left view, even if it is back. */
    @Test
    fun aDepartureAfterTheAnswerAsksAgain() {
        for (depart in PASSING_DEPARTURES) {
            forEachChange(MarmotKitException.GroupCatchingUp(GROUP_A)) {
                val question = openQuestion()
                val reopen = holdLock()
                question.answer(proceed = true)
                settle()
                state.depart(ACCOUNT, OTHER)
                reopen.complete(Unit)
                assertAskedAgainThenSentOnce()
            }
        }
    }

    /** A question closed by a switch opens again if the account is back before its change can end. */
    @Test
    fun aQuestionClosedByASwitchOpensAgainOnTheWayBack() =
        forEachChange(MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            val reopen = holdLock()
            state.switchTo(OTHER)
            awaitIdle { state.groupChangeConfirmations.pending == null }
            state.switchTo(ACCOUNT)
            reopen.complete(Unit)
            assertAskedAgainThenSentOnce()
        }

    /** Switching away right after choosing to wait does not turn that choice into a failure. */
    @Test
    fun aSwitchAfterChoosingToWaitStaysQuiet() =
        withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion().answer(proceed = false)
            state.switchTo(OTHER)
            finish()
            assertEquals(allSent, sent.toList())
            assertNull(state.toast)
        }

    /** A change waiting on the Members page can make the same person an admin first. That is what was asked for. */
    @Test
    fun aPromotionAnotherChangeAlreadyMadeIsConfirmed() =
        withWaiting(Change.Promote, MarmotKitException.AlreadyAdmin(GROUP_A, PERSON)) {
            state.switchTo(OTHER)
            state.switchTo(ACCOUNT)
            finish()
            assertEquals(allSent, sent.toList())
            assertNull(state.toast)
            assertEquals(AppText.Resource(R.string.toast_admin_added), promotion?.await()?.title)
        }

    /** Continue pressed on a dialog whose account has just left view is no choice to wait, so the notice comes. */
    @Test
    fun continuingAfterASwitchIsNotTakenAsWaiting() =
        withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            awaitIdle { questions.button(R.string.group_change_continue_anyway) != null }
            val continueAnyway = checkNotNull(questions.button(R.string.group_change_continue_anyway))
            state.switchTo(OTHER)
            continueAnyway()
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertEquals(hiddenFailure(), state.toast)
        }

    /** Dismissing via Wait or Back after a switch starts is stale and must not suppress the switch failure notice. */
    @Test
    fun dismissingWaitOrBackAfterSwitchStartStillReportsHiddenFailure() {
        val actions: List<Waiting.() -> Unit> =
            listOf(
                {
                    val wait = checkNotNull(questions.button(R.string.group_change_wait))
                    state.accountSession.handoff.beginRequest(OTHER)
                    wait()
                },
                {
                    state.accountSession.handoff.beginRequest(OTHER)
                    assertTrue(questions.pressBack())
                },
            )
        for (dismiss in actions) {
            withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
                openQuestion()
                awaitIdle { questions.button(R.string.group_change_wait) != null }
                dismiss()
                finish()
                assertEquals(allSent, sent.toList())
                assertEquals(0, acknowledgements.size)
                assertEquals(hiddenFailure(), state.toast)
            }
        }
    }

    /** A profile invite MDK already accepted during a failed sign-out is not sent a second time. */
    @Test
    fun acceptedProfileInviteDuringSignOutIsNotRetriedWhenSignOutFails() =
        withWaiting(Change.Add, failure = null) {
            val entered = CountDownLatch(1)
            val releaseReply = CountDownLatch(1)
            onSent = {
                if (entered.count > 0L) {
                    entered.countDown()
                    assertTrue(releaseReply.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS))
                }
            }
            release.complete(Unit)
            awaitIdle { entered.count == 0L }
            val teardown = beginTeardown()
            val flag = holdTeardownFlag { signOutInProgress = it }
            releaseReply.countDown()
            settle()
            teardown.complete(Unit)
            flag.complete(Unit)
            finish()
            assertEquals(allSent, sent.toList())
            assertNull(state.toast)
        }

    /** In view too, a promotion whose completion MDK does not know is not confirmed, and nothing sends it again. */
    @Test
    fun anUnknownPromotionInViewIsNotReportedAsMade() =
        withWaiting(Change.Promote, failure = null) {
            disposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
            finish()
            assertNull(state.transientNotice)
            assertNull(checkNotNull(promotion).await())
            assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), state.toast?.title)
            assertEquals(AppText.Resource(R.string.toast_group_member_change_unconfirmed), state.toast?.detail)
            assertEquals(allSent, sent.toList())
        }

    /** Add to groups gives no notice for the same event: its strip still lists the group after switching back. */
    @Test
    fun aSwitchWithTheQuestionOpenKeepsTheGroupInTheStrip() =
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            state.switchTo(OTHER)
            finish()
            assertNull(questions.button(R.string.group_change_wait))
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.toast)
            state.switchTo(ACCOUNT)
            val operation = checkNotNull(state.profileGroupInvites.state.value)
            assertTrue(state.profileGroupInvites.isVisible(operation.id))
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(listOf(ProfileGroupInviteResult.Waited, accepted), operation.groups.map { it.result })
        }

    /** Only one strip exists, so the other account's own addition reports the group it would otherwise erase. */
    @Test
    fun anotherAccountsAdditionReportsTheGroupLeftWaiting() =
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            state.switchTo(OTHER)
            finish()
            assertNull(questions.button(R.string.group_change_wait))
            assertNull(state.toast)
            startForOther()
            assertEquals(hiddenFailure(), state.toast)
            finish()
            assertEquals(allSent + (OTHER to GROUP_B), sent.toList())
            assertEquals(
                OTHER,
                state.profileGroupInvites.state.value
                    ?.account,
            )
        }

    /** A group the user chose to leave waiting, or whose account has signed out since, needs no notice. */
    @Test
    fun anotherAccountsAdditionStaysQuietAboutASettledGroup() {
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion().answer(proceed = false)
            finish()
            state.switchTo(OTHER)
            startForOther()
            finish()
            assertNull(state.toast)
        }
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion().answer(proceed = false)
            state.switchTo(OTHER)
            finish()
            startForOther()
            finish()
            assertEquals(allSent + (OTHER to GROUP_B), sent.toList())
            assertNull(state.toast)
        }
        withWaiting(Change.Add, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion()
            state.switchTo(OTHER)
            finish()
            state.finishSignOut(ACCOUNT)
            startForOther()
            finish()
            assertNull(state.toast)
        }
    }

    /** Choosing to wait while the account is in view is the user's own answer and needs no notice. */
    @Test
    fun choosingToWaitInViewStaysQuiet() =
        withWaiting(Change.Promote, MarmotKitException.GroupCatchingUp(GROUP_A)) {
            openQuestion().answer(proceed = false)
            finish()
            assertEquals(allSent, sent.toList())
            assertEquals(0, acknowledgements.size)
            assertNull(state.toast)
        }

    /** The strip leaves with its account and returns with its failed group, which can then be retried once. */
    @Test
    fun switchingBackShowsTheResultsAndKeepsRetry() =
        withWaiting(Change.Add, IllegalStateException("synthetic")) {
            val owner = state.profileGroupInvites
            val id = checkNotNull(owner.state.value).id
            assertTrue(owner.isVisible(id))
            state.switchTo(OTHER)
            assertFalse(owner.isVisible(id))
            assertNull(owner.runningRecipientIdHex)
            assertTrue("one operation runs at a time, whatever the account", owner.isRunning)
            assertFalse(state.startProfileGroupInvites(PERSON, "Alex", listOf(TARGET_B)))
            finish()
            assertFalse("stale Retry must be rejected while another account is active", owner.retry(id))
            state.switchTo(ACCOUNT)
            assertTrue(owner.isVisible(id))
            failure = null
            assertTrue(owner.retry(id))
            assertFalse(owner.retry(id))
            awaitIdle { !owner.isRunning }
            assertEquals(allSent + (ACCOUNT to GROUP_A), sent.toList())
            val accepted = ProfileGroupInviteResult.Accepted(InviteAcceptance.SENDING)
            assertEquals(List(2) { accepted }, checkNotNull(owner.state.value).groups.map { it.result })
        }

    /** A confirmed profile promotion registers in the roster queue so Members sees it while waiting. */
    @Test
    fun confirmedProfilePromotionReservesTargetInRosterQueue() =
        withWaiting(Change.Promote, failure = null) {
            val owner = GroupRosterQueueOwner(ACCOUNT, GROUP_A, state.captureMemberChanges(ACCOUNT))
            awaitIdle { state.groupRosterChanges.pending(owner).any { it.ownsMember(PERSON) } }
            state.switchTo(OTHER)
            state.switchTo(ACCOUNT)
            assertTrue(
                "Members page must still see the waiting promotion after switching back",
                state.groupRosterChanges.pending(owner).any { it.ownsMember(PERSON) },
            )
            finish()
            assertEquals(allSent, sent.toList())
            assertTrue(state.groupRosterChanges.pending(owner).isEmpty())
        }

    /** Overlapping hidden member-change failures and teardown notices are queued so none is dropped. */
    @Test
    fun overlappingHiddenFailureNoticesAreRetainedInOrder() =
        runBlocking {
            val waiting = Waiting(Change.Promote, failure = null)
            try {
                withTimeout(BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.present(R.string.toast_couldnt_sign_out)
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_remove_member,
                        listOf("Group B"),
                    ) { true }
                    assertEquals(AppText.Resource(R.string.toast_couldnt_sign_out), state.toast?.title)
                    state.clearToast()
                    assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), state.toast?.title)
                    state.clearToast()
                    assertEquals(AppText.Resource(R.string.toast_couldnt_remove_member), state.toast?.title)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Two identical hidden failures followed by a distinct notice each advance the queue without stalling. */
    @Test
    fun identicalHiddenFailureNoticesEachAdvanceAndDoNotStallQueue() =
        runBlocking {
            val waiting = Waiting(Change.Promote, failure = null)
            try {
                withTimeout(BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_remove_member,
                        listOf("Group B"),
                    ) { true }
                    val first = checkNotNull(state.toast)
                    val firstCount = state.raisedToasts
                    val firstSequence = state.hiddenToastQueue.shownSequence
                    state.clearToast(first)
                    val second = checkNotNull(state.toast)
                    assertTrue("second identical notice must replace the first instance", second !== first)
                    assertEquals(first, second)
                    assertEquals(firstCount, state.raisedToasts)
                    assertEquals(firstSequence + 1, state.hiddenToastQueue.shownSequence)
                    state.clearToast(second)
                    assertEquals(AppText.Resource(R.string.toast_couldnt_remove_member), state.toast?.title)
                    assertEquals(firstCount, state.raisedToasts)
                    assertEquals(firstSequence + 2, state.hiddenToastQueue.shownSequence)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Completing an account wipe retires hidden failure notices queued behind another snackbar. */
    @Test
    fun wipingAccountRetiresItsQueuedHiddenFailureNotice() =
        runBlocking {
            val waiting = Waiting(Change.Promote, failure = null)
            try {
                withTimeout(BODY_TIMEOUT_MILLIS) {
                    val state = waiting.state
                    state.present(R.string.toast_couldnt_sign_out)
                    state.reportHiddenMemberChangeFailure(
                        ACCOUNT,
                        R.string.toast_couldnt_update_admin,
                        listOf("Group A"),
                    ) { true }
                    state.finishWipe(ACCOUNT)
                    assertEquals(AppText.Resource(R.string.toast_couldnt_sign_out), state.toast?.title)
                    state.clearToast()
                    assertNull(state.toast)
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Make admin on a profile is refused while a removal of the same person is waiting on the Members page. */
    @Test
    fun promotionIsRefusedWhileARemovalOfTheSamePersonWaits() =
        runBlocking {
            val waiting = Waiting(Change.Promote, failure = null)
            try {
                withTimeout(BODY_TIMEOUT_MILLIS) {
                    val owner = GroupRosterQueueOwner(ACCOUNT, GROUP_A, waiting.state.captureMemberChanges(ACCOUNT))
                    val removalStarted = CompletableDeferred<Unit>()
                    val finishRemoval = CompletableDeferred<Unit>()
                    val running =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            waiting.state.groupRosterChanges.submit(
                                owner,
                                OptimisticGroupRosterMutation.Remove("f5".repeat(32)),
                            ) { _, _ ->
                                removalStarted.complete(Unit)
                                finishRemoval.await()
                                GroupRosterChangeResult(listOf(true))
                            }
                        }
                    val queued =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            waiting.state.groupRosterChanges.submit(
                                owner,
                                OptimisticGroupRosterMutation.Remove(PERSON),
                            ) { _, _ -> GroupRosterChangeResult(listOf(true)) }
                        }
                    removalStarted.await()
                    assertNull(waiting.state.promoteProfileInGroup(PERSON, GROUP_A, TARGET_A.title))
                    assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), waiting.state.toast?.title)
                    assertEquals(
                        AppText.Resource(R.string.toast_group_member_changes_busy),
                        waiting.state.toast?.detail,
                    )
                    assertTrue(waiting.sent.isEmpty())
                    finishRemoval.complete(Unit)
                    running.join()
                    queued.join()
                    assertTrue(waiting.sent.isEmpty())
                }
            } finally {
                waiting.release.complete(Unit)
                waiting.close()
            }
        }

    /** Runs [block] for an addition to two groups and for a promotion, each waiting for the first group's lock. */
    private fun forEachChange(
        failure: Throwable? = null,
        block: suspend Waiting.() -> Unit,
    ) = Change.entries.forEach { withWaiting(it, failure, block) }

    private fun withWaiting(
        change: Change,
        failure: Throwable?,
        block: suspend Waiting.() -> Unit,
    ) = runBlocking {
        val waiting = Waiting(change, failure)
        try {
            withTimeout(BODY_TIMEOUT_MILLIS) {
                waiting.start()
                waiting.block()
            }
        } finally {
            waiting.release.complete(Unit)
            waiting.close()
        }
    }

    private enum class Change { Add, Promote }

    /** One confirmed [change] behind a held lock. Native fails group A with [failure] while that is set. */
    private class Waiting(
        private val change: Change,
        @Volatile var failure: Throwable?,
    ) {
        val release = CompletableDeferred<Unit>()
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val acknowledgements = CopyOnWriteArrayList<String>()

        /** Runs as each attempt reaches native, before it returns. */
        @Volatile var onSent: () -> Unit = {}

        /** What native says about a change it did not fail. */
        @Volatile var disposition = SendAcceptDispositionFfi.PUBLISHED
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(StateBNoDrafts),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID), stateBAccount(OTHER, "d4".repeat(32))),
                activeAccountRef = ACCOUNT,
                initialMarmotRuntime = AppMarmotRuntime("test", native()),
            )

        /** Every attempt the confirmed change makes, for the account that confirmed it. */
        val allSent =
            when (change) {
                Change.Add -> listOf(ACCOUNT to GROUP_A, ACCOUNT to GROUP_B)
                Change.Promote -> listOf(ACCOUNT to GROUP_A)
            }
        private val scope = CoroutineScope(Job() + Dispatchers.Main)
        val questions = MountedQuestions(state)
        var promotion: Deferred<TransientNotice?>? = null
            private set

        suspend fun start() {
            holdLock(release)
            if (change == Change.Add) {
                assertTrue(state.startProfileGroupInvites(PERSON, "Alex", listOf(TARGET_A, TARGET_B)))
                awaitIdle {
                    val operation = state.profileGroupInvites.state.value
                    operation?.groups?.first()?.result == ProfileGroupInviteResult.Adding
                }
            } else {
                promotion =
                    scope.async(start = CoroutineStart.UNDISPATCHED) {
                        state.promoteProfileInGroup(PERSON, GROUP_A, TARGET_A.title)
                    }
            }
        }

        /** Holds group A's lock until [release] completes, as another change to that group does. */
        suspend fun holdLock(release: CompletableDeferred<Unit> = CompletableDeferred()): CompletableDeferred<Unit> {
            val held = CompletableDeferred<Unit>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                state.withGroupCommitLock(ACCOUNT, GROUP_A) {
                    held.complete(Unit)
                    release.await()
                }
            }
            held.await()
            return release
        }

        /** Checks that a new question opens before anything is acknowledged, and that continuing sends group A once. */
        suspend fun assertAskedAgainThenSentOnce() {
            val again = openQuestion()
            assertEquals(0, acknowledgements.size)
            assertEquals(List(2) { ACCOUNT to GROUP_A }, sent.toList())
            failure = null
            again.answer(proceed = true)
            finish()
            assertEquals(List(2) { ACCOUNT to GROUP_A } + allSent, sent.toList())
            assertEquals(1, acknowledgements.size)
            assertNull(state.toast)
        }

        /** Opens the lock and waits until MDK's question about group A is on screen. */
        suspend fun openQuestion(): GroupChangeConfirmation {
            release.complete(Unit)
            awaitIdle { state.groupChangeConfirmations.pending != null }
            questions.awaitButton(R.string.group_change_wait)
            return checkNotNull(state.groupChangeConfirmations.pending)
        }

        /** Starts a sign-out of the change's account that runs until the result completes. */
        fun beginTeardown(): CompletableDeferred<Unit> {
            val ended = CompletableDeferred<Unit>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                state.accountSession.teardownSuppression.suppressing(ACCOUNT) { ended.await() }
            }
            return ended
        }

        /** Shows that a sign-out or wipe runs, by [flag], until the result completes. */
        fun holdTeardownFlag(flag: WhiteNoiseAppState.(running: Boolean) -> Unit) = state.holdTeardownFlag(scope, flag)

        /** Starts an addition of its own for the other account, now in view. */
        fun startForOther() = assertTrue(state.startProfileGroupInvites(PERSON, "Alex", listOf(TARGET_B)))

        /**
         * Opens the lock and waits for the change to end. A strip whose account or runtime is gone counts as no longer
         * running before its work has stopped, so this waits for the strip itself and then lets the rest run out.
         */
        suspend fun finish() {
            release.complete(Unit)
            awaitIdle {
                promotion?.isCompleted != false &&
                    state.profileGroupInvites.state.value
                        ?.isTerminal != false
            }
            settle()
        }

        suspend fun settle() = repeat(SETTLE_POLLS) { idle() }

        fun close() {
            scope.cancel()
            questions.close()
        }

        /** The test thread is Robolectric's main thread, whose looper and clock only advance between these polls. */
        suspend fun awaitIdle(done: () -> Boolean) = withTimeout(TIMEOUT_MILLIS) { while (!done()) idle() }

        suspend fun idle() {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(POLL_MILLIS, TimeUnit.MILLISECONDS)
            questions.drawFrame()
            delay(POLL_MILLIS)
        }

        /** The notice for group A's failure while the other account is in view. */
        fun hiddenFailure(): ToastMessage {
            val title =
                when (change) {
                    Change.Add -> R.string.toast_couldnt_add_members
                    Change.Promote -> R.string.toast_couldnt_update_admin
                }
            val names = listOf(TARGET_A.title, state.accountDisplayNameCached(ACCOUNT_ID))
            return ToastMessage(
                title = AppText.Resource(title),
                detail = AppText.Resource(R.string.toast_member_change_check_group, names),
            )
        }

        fun native(): MarmotInterface =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                proxy,
                method,
                arguments,
                ->
                val args = arguments.orEmpty()
                when (val name = method.name.substringBefore('-')) {
                    "equals" -> proxy === args.first()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ProfileGroupChangeRuntime"
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "groupCommitDelivery" -> null
                    "acknowledgeGroupCatchingUp" -> acknowledgements.add(args[1] as String)
                    "inviteMembersDetailed", "promoteAdminDetailed" -> {
                        val group = args[1] as String
                        sent += (args[0] as String) to group
                        onSent()
                        val refusal = failure?.takeIf { group == GROUP_A }
                        val sentResult = testGroupMutationResult(listOf(ACCOUNT_ID, PERSON), listOf(ACCOUNT_ID))
                        val result =
                            sentResult.copy(summary = sentResult.summary.copy(acceptDisposition = disposition))
                        when {
                            refusal != null -> failSuspendedNativeCall(arguments, refusal)
                            name == "promoteAdminDetailed" -> result
                            else -> result.asTestInviteResult(listOf(PERSON))
                        }
                    }
                    else -> error("Unexpected native call: $name")
                }
            } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        val ACCOUNT_ID = ConversationTimelineTestIds.ACCOUNT_ID
        const val OTHER = "other-account"
        const val TIMEOUT_MILLIS = 10_000L
        const val BODY_TIMEOUT_MILLIS = 30_000L
        const val POLL_MILLIS = 10L
        const val SETTLE_POLLS = 10
        val PERSON = "e3".repeat(32)
        val GROUP_A = "a1".repeat(32)
        val GROUP_B = "b1".repeat(32)
        val TARGET_A = ProfileGroupInviteTarget(GROUP_A, "Group A")
        val TARGET_B = ProfileGroupInviteTarget(GROUP_B, "Group B")
    }
}
