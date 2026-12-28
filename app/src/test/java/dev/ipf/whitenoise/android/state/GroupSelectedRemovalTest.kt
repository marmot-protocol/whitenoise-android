package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

/** Removing several people after one confirmation: who is sent to native, who comes back and what is reported. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupSelectedRemovalTest {
    private val ana = "a1".repeat(32)
    private val ben = "b2".repeat(32)
    private val cleo = "c3".repeat(32)

    /** Forty people pass the queue's limit of 32 waiting changes and reach native together, without anyone else. */
    @Test
    fun oneConfirmationSendsEverySelectedPersonInOneCall() =
        removing(List(40) { "%064x".format(it + 1) } + ana) { native, controller ->
            val selected = List(40) { "%064x".format(it + 1) }
            assertTrue(controller.removeSelectedMembers(selected))
            assertEquals(listOf(selected), native.calls.toList())
            assertEquals(listOf("alice", ana), controller.members.map { it.memberIdHex })
            val removed = AppText.Plural(R.plurals.toast_members_removed, 40)
            assertEquals(removed, controller.appState.transientNotice?.title)
            assertNull(controller.appState.toast)
        }

    /** The rows leave at once under one queue entry, and a waiting invite keeps its own later turn. */
    @Test
    fun selectedPeopleLeaveTheRosterAtOnceUnderOneEntryBesideAWaitingInvite() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            native.onRemove = { ids ->
                entered.complete(Unit)
                release.await()
                native.remove(ids)
            }
            val removal = async { controller.removeSelectedMembers(listOf(ana, ben)) }
            entered.await()
            val dee = "d4".repeat(32)
            val invite = async(start = CoroutineStart.UNDISPATCHED) { controller.inviteMembers(listOf(dee)) }
            assertEquals(listOf("alice", cleo), controller.presentedMembers.map { it.memberIdHex })
            assertEquals(2, controller.queuedRosterChanges.size)
            assertTrue("the invite waits for the removal", native.invited.isEmpty())
            release.complete(Unit)
            assertTrue(removal.await())
            assertTrue(invite.await())
            assertEquals(listOf(listOf(ana, ben)), native.calls.toList())
            assertEquals(listOf("alice", cleo, dee), controller.members.map { it.memberIdHex })
        }

    /** The viewer is never sent, even when a caller names them. */
    @Test
    fun theViewersOwnIdIsNeverSent() =
        removing(listOf(ana)) { native, controller ->
            assertTrue(controller.removeSelectedMembers(listOf("ALICE", ana, ana.uppercase())))
            assertEquals(listOf(listOf(ana)), native.calls.toList())
            assertFalse(controller.removeSelectedMembers(listOf("alice")))
            assertEquals(1, native.calls.size)
        }

    /** Rights are read again before sending, so an admin demoted after confirming removes nobody. */
    @Test
    fun losingAdminRightsAfterConfirmingRemovesNobodyAndSaysWho() =
        removing(listOf(ana, ben)) { native, controller ->
            native.admins = listOf(ben)
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben)))
            assertTrue(native.calls.isEmpty())
            assertEquals(listOf("alice", ana, ben), controller.presentedMembers.map { it.memberIdHex })
            assertNotRemoved(controller, listOf("Ana", "Ben"), R.string.group_change_reason_not_admin)
        }

    /** A confirmed removal still finishes for its confirming account after switching accounts and stays quiet. */
    @Test
    fun switchingAccountWhileWaitingStillRemovesAndStaysQuiet() =
        removing(listOf(ana, ben)) { native, controller ->
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                async {
                    controller.appState.withGroupCommitLock("alice", "group") {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()
            val removal = async { runCatching { controller.removeSelectedMembers(listOf(ana, ben)) } }
            waitUntil { controller.presentedMembers.size == 1 }
            controller.appState.replaceActiveAccountForTest("bea")
            release.complete(Unit)
            holder.await()
            assertTrue(removal.await().getOrDefault(false))
            assertEquals(listOf(listOf(ana, ben)), native.calls.toList())
            assertNull(controller.appState.toast)
            assertNull(controller.appState.transientNotice)
        }

    /** An accepted-pending removal after switching accounts stays quiet rather than reporting failure. */
    @Test
    fun acceptedPendingRemovalAfterSwitchDoesNotReportFailure() =
        removing(listOf(ana, ben)) { native, controller ->
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                async {
                    controller.appState.withGroupCommitLock("alice", "group") {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()
            native.onRemove = {
                native.remove(it, disposition = dev.ipf.marmotkit.SendAcceptDispositionFfi.ACCEPTED_PENDING)
            }
            val removal = async { runCatching { controller.removeSelectedMembers(listOf(ana, ben)) } }
            waitUntil { controller.presentedMembers.size == 1 }
            controller.appState.replaceActiveAccountForTest("bea")
            release.complete(Unit)
            holder.await()
            assertFalse(removal.await().getOrDefault(true))
            assertEquals(listOf(listOf(ana, ben)), native.calls.toList())
            assertNull("accepted-pending removal must not show a failure toast", controller.appState.toast)
            assertNull(controller.appState.transientNotice)
        }

    /** A completion-unknown multi-person removal after switching accounts reports the hidden group-named notice. */
    @Test
    fun completionUnknownRemovalAfterSwitchReportsHiddenFailure() =
        removing(listOf(ana, ben)) { native, controller ->
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                async {
                    controller.appState.withGroupCommitLock("alice", "group") {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()
            native.onRemove = {
                native.remove(it, disposition = dev.ipf.marmotkit.SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            }
            val removal = async { runCatching { controller.removeSelectedMembers(listOf(ana, ben)) } }
            waitUntil { controller.presentedMembers.size == 1 }
            controller.appState.replaceActiveAccountForTest("bea")
            release.complete(Unit)
            holder.await()
            assertFalse(removal.await().getOrDefault(true))
            assertEquals(
                AppText.Resource(R.string.toast_couldnt_remove_member),
                controller.appState.toast?.title,
            )
            assertTrue(
                controller.appState.toast?.detail is AppText.Resource &&
                    (controller.appState.toast?.detail as AppText.Resource).resId ==
                    R.string.toast_member_change_check_group,
            )
        }

    /** A removal that fails after the chat is closed reports the hidden group-named failure notice. */
    @Test
    fun failingAfterClosingChatReportsHiddenGroupNamedFailure() =
        removing(listOf(ana, ben)) { native, controller ->
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                async {
                    controller.appState.withGroupCommitLock("alice", "group") {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()
            native.onRemove = { throw IllegalStateException("relay offline") }
            val removal = async { runCatching { controller.removeSelectedMembers(listOf(ana, ben)) } }
            waitUntil { controller.presentedMembers.size == 1 }
            controller.onCleared()
            release.complete(Unit)
            holder.await()
            assertFalse(removal.await().getOrDefault(true))
            assertEquals(
                AppText.Resource(R.string.toast_couldnt_remove_member),
                controller.appState.toast?.title,
            )
            assertTrue(
                controller.appState.toast?.detail is AppText.Resource &&
                    (controller.appState.toast?.detail as AppText.Resource).resId ==
                    R.string.toast_member_change_check_group,
            )
        }

    /** Someone who leaves after the confirmation counts as done, and only the others are sent. */
    @Test
    fun someoneWhoLeftBeforeTheCallIsNotSentAndCountsAsDone() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.roster -= ben
            assertTrue(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(listOf(listOf(ana)), native.calls.toList())
            assertEquals(AppText.Plural(R.plurals.toast_members_removed, 2), controller.appState.transientNotice?.title)
        }

    /** When everyone selected has already left there is nothing to send, and nothing failed. */
    @Test
    fun everyoneHavingLeftNeedsNoCall() =
        removing(listOf(ana, ben)) { native, controller ->
            native.roster = listOf("alice")
            assertTrue(controller.removeSelectedMembers(listOf(ana, ben)))
            assertTrue(native.calls.isEmpty())
            assertNull(controller.appState.toast)
        }

    /**
     * MDK refuses the whole list before it commits anything when one person is no longer a member. The others are
     * still removed, by a call that holds only them.
     */
    @Test
    fun someoneLeavingDuringTheCallDoesNotKeepTheOthersInTheGroup() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { ids ->
                if (ben in ids) {
                    native.roster -= ben
                    throw MarmotKitException.MemberNotInGroup("group", ben)
                }
                native.remove(ids)
            }
            assertTrue(controller.removeSelectedMembers(listOf(ana, ben, cleo)))
            assertEquals(listOf(listOf(ana, ben, cleo), listOf(ana, cleo)), native.calls.toList())
            assertEquals(listOf("alice"), controller.members.map { it.memberIdHex })
            assertNull(controller.appState.toast)
        }

    /**
     * A teardown that starts before readback after a definite MemberNotInGroup refusal pauses the removal instead of
     * dropping it; if the teardown is refused, the roster is revalidated and only the remaining members are removed.
     */
    @Test
    fun aRefusedTeardownDuringMemberNotInGroupReadbackRetriesRemainingMembers() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            val startTeardown = CompletableDeferred<Unit>()
            val suppressed = java.util.concurrent.CountDownLatch(1)
            val releaseTeardown = CompletableDeferred<Unit>()
            val teardown =
                async(start = CoroutineStart.UNDISPATCHED) {
                    startTeardown.await()
                    controller.appState.accountSession.teardownSuppression.suppressing("alice") {
                        suppressed.countDown()
                        releaseTeardown.await()
                    }
                }
            var firstCall = true
            native.onRemove = { ids ->
                if (firstCall) {
                    firstCall = false
                    native.roster -= ben
                    startTeardown.complete(Unit)
                    assertTrue(suppressed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw MarmotKitException.MemberNotInGroup("group", ben)
                }
                native.remove(ids)
            }
            val removal = async { controller.removeSelectedMembers(listOf(ana, ben, cleo)) }
            waitUntil { native.calls.size == 1 && controller.appState.teardownRunning("alice") }
            delay(50)
            assertFalse("refused teardown must keep the confirmed removal pending", removal.isCompleted)
            releaseTeardown.complete(Unit)
            teardown.await()
            assertTrue(removal.await())
            assertEquals(listOf(listOf(ana, ben, cleo), listOf(ana, cleo)), native.calls.toList())
            assertEquals(listOf("alice"), controller.members.map { it.memberIdHex })
            assertNull(controller.appState.toast)
        }

    /** The same refusal is not repeated when the roster still lists everyone. */
    @Test
    fun aMembershipRefusalTheRosterDoesNotExplainIsReportedOnce() =
        removing(listOf(ana, ben)) { native, controller ->
            native.onRemove = { throw MarmotKitException.MemberNotInGroup("group", ben) }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(1, native.calls.size)
            assertNotRemoved(controller, listOf("Ana", "Ben"), R.string.error_try_again)
        }

    /** A failed reply is checked against the roster, so only the people still in the group return and are named. */
    @Test
    fun aFailureRestoresAndNamesOnlyPeopleStillInTheGroup() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = {
                native.roster -= ana
                throw MarmotKitException.Runtime("private")
            }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben, cleo)))
            assertEquals(1, native.calls.size)
            assertEquals(listOf("alice", ben, cleo), controller.presentedMembers.map { it.memberIdHex })
            assertNotRemoved(controller, listOf("Ben", "Cleo"), R.string.error_try_again)
        }

    /** A roster that cannot be read after a failed reply is reported as unconfirmed, for everyone selected. */
    @Test
    fun anUnreadableRosterAfterAFailureIsReportedAsUnconfirmed() =
        removing(listOf(ana, ben)) { native, controller ->
            native.onRemove = {
                native.readable = false
                throw MarmotKitException.Runtime("private")
            }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben)))
            assertNotRemoved(controller, listOf("Ana", "Ben"), R.string.toast_group_member_change_unconfirmed)
        }

    /**
     * MDK takes everyone off the list as soon as it accepts the change. Until a relay confirms it, everyone else still
     * sees them in the group, so the empty list is no proof.
     */
    @Test
    fun anUnconfirmedRemovalIsStillSendingWhenEverySelectedPersonIsOffTheList() {
        assertUnconfirmedRemovalIsStillSending(listOf(ana, ben), stillListed = emptyList())
    }

    /** The one call covers both people, so the list showing only one of them gone changes nothing. */
    @Test
    fun anUnconfirmedRemovalIsStillSendingWhenSomeSelectedPeopleAreOffTheList() {
        assertUnconfirmedRemovalIsStillSending(listOf(ana, ben), stillListed = listOf(ben))
    }

    /** People who are still listed have not failed to be removed either. */
    @Test
    fun anUnconfirmedRemovalIsStillSendingWhenNoSelectedPersonIsOffTheList() {
        assertUnconfirmedRemovalIsStillSending(listOf(ana, ben), stillListed = listOf(ana, ben))
    }

    /** Selecting a single person follows the same rule. */
    @Test
    fun anUnconfirmedRemovalOfOneSelectedPersonIsStillSendingOnceTheyAreOffTheList() {
        assertUnconfirmedRemovalIsStillSending(listOf(ana), stillListed = emptyList())
    }

    /** A single selected person who is still listed has not failed to be removed either. */
    @Test
    fun anUnconfirmedRemovalOfOneSelectedPersonIsStillSendingWhileTheyAreListed() {
        assertUnconfirmedRemovalIsStillSending(listOf(ana), stillListed = listOf(ana))
    }

    /** MDK can give the change up later. The next change reads the list first and finds the people in it again. */
    @Test
    fun theNextChangeReadsTheListAgainAfterAnUnconfirmedRemoval() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { native.remove(it, SendAcceptDispositionFfi.COMPLETION_UNKNOWN) }
            controller.removeSelectedMembers(listOf(ana, ben))
            assertEquals(listOf("alice", cleo), controller.members.map { it.memberIdHex })
            native.roster = listOf("alice", ana, ben, cleo)
            native.onRemove = { native.remove(it) }
            val reads = native.reads
            assertTrue(controller.removeMember(controller.members.single { it.memberIdHex == cleo }))
            assertEquals("the list is read before the next call", reads + 1, native.reads)
            assertEquals(listOf(listOf(ana, ben), listOf(cleo)), native.calls.toList())
            assertEquals(listOf("alice", ana, ben), controller.members.map { it.memberIdHex })
        }

    /** A reply that got lost after MDK took the change is no confirmation, and the change may still go out. */
    @Test
    fun aRemovalWhoseReplyIsLostIsStillSendingWhenTheListIsAlreadyShorter() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { ids ->
                native.remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
                throw MarmotKitException.Runtime("private")
            }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(1, native.calls.size)
            assertStillSending(controller)
        }

    /** MDK refuses before it commits anything when everyone has just left, so nothing is waiting to be sent. */
    @Test
    fun everyoneLeavingDuringTheCallIsDoneWithoutASecondCall() =
        removing(listOf(ana, ben)) { native, controller ->
            native.onRemove = {
                native.roster = listOf("alice")
                throw MarmotKitException.MemberNotInGroup("group", ana)
            }
            assertTrue(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(1, native.calls.size)
            assertEquals(AppText.Plural(R.plurals.toast_members_removed, 2), controller.appState.transientNotice?.title)
        }

    /** The call without someone who had just left can be unconfirmed too, and then nothing more is sent. */
    @Test
    fun anUnconfirmedCallAfterAMembershipRefusalIsTheLastOne() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { ids ->
                if (ben in ids) {
                    native.roster -= ben
                    throw MarmotKitException.MemberNotInGroup("group", ben)
                }
                native.remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben, cleo)))
            assertEquals(listOf(listOf(ana, ben, cleo), listOf(ana, cleo)), native.calls.toList())
            assertEquals(listOf(ana, cleo), native.unpublished.toList())
            assertStillSending(controller)
        }

    /** One question covers everyone selected, and someone leaving while it is open is dropped from the retry. */
    @Test
    fun continuingPastADeviceWarningSendsOnlyPeopleStillInTheGroup() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { ids ->
                if (native.calls.size == 1) throw MarmotKitException.GroupCatchingUp("group") else native.remove(ids)
            }
            val removal = async { controller.removeSelectedMembers(listOf(ana, ben, cleo)) }
            waitUntil { controller.appState.groupChangeConfirmations.pending != null }
            val question = checkNotNull(controller.appState.groupChangeConfirmations.pending)
            assertEquals(listOf(ana, ben, cleo), question.target.affectedMemberIds)
            native.roster -= ben
            question.answer(proceed = true)
            assertTrue(removal.await())
            assertEquals(listOf(listOf(ana, ben, cleo), listOf(ana, cleo)), native.calls.toList())
        }

    /** Choosing Wait keeps everyone, without an error for a change the admin put off. */
    @Test
    fun choosingToWaitKeepsEveryoneAndStaysQuiet() =
        removing(listOf(ana, ben)) { native, controller ->
            native.onRemove = { throw MarmotKitException.GroupCatchingUp("group") }
            val removal = async { controller.removeSelectedMembers(listOf(ana, ben)) }
            waitUntil { controller.appState.groupChangeConfirmations.pending != null }
            checkNotNull(controller.appState.groupChangeConfirmations.pending).answer(proceed = false)
            assertFalse(removal.await())
            assertEquals(1, native.calls.size)
            assertEquals(listOf("alice", ana, ben), controller.presentedMembers.map { it.memberIdHex })
            assertNull(controller.appState.toast)
            assertNull(controller.appState.transientNotice)
        }

    /** A full queue refuses the change without telling the page to drop its selection. */
    @Test
    fun aFullQueueKeepsTheSelection() =
        removing(listOf(ana, ben)) { native, controller ->
            val owner = checkNotNull(controller.currentRosterChangeOwner())
            val release = CompletableDeferred<Unit>()
            val waiting =
                List(32) { index ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        val invite = OptimisticGroupRosterMutation.Invite(listOf("%064x".format(index + 1)))
                        controller.appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                            release.await()
                            GroupRosterChangeResult(listOf(true))
                        }
                    }
                }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben), onAdmitted = { error("not admitted") }))
            assertEquals(AppText.Resource(R.string.toast_group_member_changes_busy), controller.appState.toast?.detail)
            release.complete(Unit)
            waiting.forEach { it.await() }
            assertTrue(native.calls.isEmpty())
        }

    /**
     * Removes [selected] while MDK's reply is unconfirmed in either way and its list keeps [stillListed]. The message
     * comes from the reply alone, nothing is sent again, and the next change reads the list before it is sent.
     */
    private fun assertUnconfirmedRemovalIsStillSending(
        selected: List<String>,
        stillListed: List<String>,
    ) {
        val unconfirmed = listOf(SendAcceptDispositionFfi.COMPLETION_UNKNOWN, SendAcceptDispositionFfi.ACCEPTED_PENDING)
        unconfirmed.forEach { disposition ->
            removing(listOf(ana, ben, cleo)) { native, controller ->
                native.onRemove = { native.remove(it, disposition, stillListed) }
                val listed = listOf("alice", ana, ben, cleo) - (selected - stillListed.toSet()).toSet()
                assertFalse("$disposition is no confirmation", controller.removeSelectedMembers(selected))
                assertEquals(listOf(selected), native.calls.toList())
                assertEquals(selected, native.unpublished.toList())
                assertEquals(listed, controller.presentedMembers.map { it.memberIdHex })
                assertStillSending(controller)
                val reads = native.reads
                native.onRemove = { native.remove(it) }
                assertTrue(controller.removeMember(controller.members.single { it.memberIdHex == cleo }))
                assertEquals("the queue still doubts the list", reads + 1, native.reads)
                assertEquals(listOf(selected, listOf(cleo)), native.calls.toList())
            }
        }
    }

    /**
     * Asserts the notice that Chat info also shows while a change is waiting. It has no action, so it offers no Retry,
     * and there is neither an error nor a success message beside it.
     */
    private fun assertStillSending(controller: ConversationController) {
        assertNull("an error would call the removal failed", controller.appState.toast)
        assertNull(controller.lastMutationError)
        val notice = checkNotNull(controller.appState.transientNotice)
        assertEquals(AppText.Resource(R.string.group_pending_commit_sending_title), notice.title)
        assertEquals(AppText.Resource(R.string.group_pending_commit_sending_body), notice.detail)
        assertEquals(TransientNoticeKind.Information, notice.kind)
        assertEquals(ConversationNoticeDestination("alice", "group"), notice.conversation)
    }

    /** Asserts one message that names exactly [names] and gives [reason], with no second record of it. */
    private fun assertNotRemoved(
        controller: ConversationController,
        names: List<String>,
        reason: Int,
    ) {
        val toast = checkNotNull(controller.appState.toast)
        assertEquals(
            AppText.Resource(R.string.toast_couldnt_remove_people, listOf(AppText.People(names, unnamed = 0))),
            toast.title,
        )
        assertEquals(AppText.Resource(reason), toast.detail)
        assertNull(controller.appState.transientNotice)
        assertNull(controller.lastMutationError)
    }

    /** Runs [body] for alice, an admin whose group also holds [others], against a scripted native roster. */
    private fun removing(
        others: List<String>,
        body: suspend CoroutineScope.(ScriptedRosterNative, ConversationController) -> Unit,
    ) = runBlocking {
        val native = ScriptedRosterNative(listOf("alice") + others)
        val controller = readyQueuedRemovalController(native.runtime(), native.roster)
        mapOf(ana to "Ana", ben to "Ben", cleo to "Cleo").forEach(controller.appState::setContactNickname)
        try {
            withTimeout(10_000) { body(native, controller) }
        } finally {
            controller.onCleared()
        }
    }

    /** Lets other coroutines run until [condition] holds. */
    private suspend fun waitUntil(condition: () -> Boolean) {
        while (!condition()) delay(5)
    }
}
