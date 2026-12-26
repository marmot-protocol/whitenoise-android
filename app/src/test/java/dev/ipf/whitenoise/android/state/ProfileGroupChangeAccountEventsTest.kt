package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private typealias Change = ProfileGroupChangeKind
private typealias Waiting = ProfileGroupChangeWaiting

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

    /** An unconfirmed Add to groups result after a switch raises one named notice and is not resent by Retry. */
    @Test
    fun unconfirmedAddToGroupsAfterSwitchReportsHiddenNoticeAndRetryDoesNotResendIt() {
        withWaiting(Change.Add, failure = null) {
            onSent = {
                disposition =
                    if (sent.last().second == GROUP_A) {
                        SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                    } else {
                        SendAcceptDispositionFfi.PUBLISHED
                    }
            }
            state.switchTo(OTHER)
            finish()
            assertEquals(hiddenFailure(), state.toast)
            state.clearToast()
            startForOther()
            finish()
            assertNull(state.toast)
        }
        withWaiting(Change.Add, failure = IllegalStateException("synthetic")) {
            disposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
            val owner = state.profileGroupInvites
            val id = checkNotNull(owner.state.value).id
            state.switchTo(OTHER)
            finish()
            val bothNamed =
                ToastMessage(
                    title = AppText.Resource(R.string.toast_couldnt_add_members),
                    detail =
                        AppText.Resource(
                            R.string.toast_member_change_check_group,
                            listOf(
                                "${TARGET_A.title} and ${TARGET_B.title}",
                                state.accountDisplayNameCached(ACCOUNT_ID),
                            ),
                        ),
                )
            assertEquals(bothNamed, state.toast)
            state.clearToast()
            state.switchTo(ACCOUNT)
            failure = null
            disposition = SendAcceptDispositionFfi.PUBLISHED
            val retryLock = holdLock()
            assertTrue(owner.retry(id))
            state.switchTo(OTHER)
            retryLock.complete(Unit)
            awaitIdle { !owner.isRunning }
            settle()
            assertEquals(allSent + (ACCOUNT to GROUP_A), sent.toList())
            assertNull(state.toast)
        }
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

    private companion object {
        const val ACCOUNT = PROFILE_CHANGE_ACCOUNT
        val ACCOUNT_ID = PROFILE_CHANGE_ACCOUNT_ID
        const val OTHER = PROFILE_CHANGE_OTHER
        const val TIMEOUT_MILLIS = PROFILE_CHANGE_TIMEOUT_MILLIS
        const val BODY_TIMEOUT_MILLIS = PROFILE_CHANGE_BODY_TIMEOUT_MILLIS
        val PERSON = PROFILE_CHANGE_PERSON
        val GROUP_A = PROFILE_CHANGE_GROUP_A
        val GROUP_B = PROFILE_CHANGE_GROUP_B
        val TARGET_A = PROFILE_CHANGE_TARGET_A
        val TARGET_B = PROFILE_CHANGE_TARGET_B
    }
}
