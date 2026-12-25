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

    /** A removal still waiting its turn when the account changes neither runs nor reports to the next account. */
    @Test
    fun switchingAccountWhileWaitingRemovesNobodyAndStaysQuiet() =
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
            controller.appState.switchActiveAccountForTest("bea")
            release.complete(Unit)
            holder.await()
            assertFalse(removal.await().getOrDefault(false))
            assertTrue(native.calls.isEmpty())
            assertNull(controller.appState.toast)
            assertNull(controller.appState.transientNotice)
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

    /** Native returning without a confirmed completion is settled by reading the roster again. */
    @Test
    fun anUnclearCompletionIsSettledByTheRoster() =
        removing(listOf(ana, ben)) { native, controller ->
            native.onRemove = { ids -> native.remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN) }
            assertTrue(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(1, native.calls.size)
            assertEquals("one read before the call and one after it", 2, native.reads)
            assertEquals(AppText.Plural(R.plurals.toast_members_removed, 2), controller.appState.transientNotice?.title)
        }

    /** MDK may already have shown this removal to a relay, so it is unconfirmed rather than failed. */
    @Test
    fun aRemovalWithAnUnknownCompletionStaysUnconfirmedAndIsNotSentAgain() {
        assertKeptRemovalStaysUnconfirmed(SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
    }

    /** MDK still holds this removal and publishes it later, so it is unconfirmed rather than failed. */
    @Test
    fun aRemovalAcceptedButNotPublishedStaysUnconfirmedAndIsNotSentAgain() {
        assertKeptRemovalStaysUnconfirmed(SendAcceptDispositionFfi.ACCEPTED_PENDING)
    }

    /** Someone who left on their own is done. The others stay in the list, unconfirmed, and only they are named. */
    @Test
    fun aKeptRemovalNamesOnlyPeopleStillInTheList() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { native.remove(listOf(ana), SendAcceptDispositionFfi.ACCEPTED_PENDING) }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben, cleo)))
            assertEquals(1, native.calls.size)
            assertEquals(listOf("alice", ben, cleo), controller.presentedMembers.map { it.memberIdHex })
            assertNotRemoved(controller, listOf("Ben", "Cleo"), R.string.toast_group_member_change_unconfirmed)
        }

    /** The call without someone who had just left can be kept too, and then even a shorter list sends nothing more. */
    @Test
    fun aKeptCallAfterAMembershipRefusalIsTheLastOne() =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { ids ->
                if (ben in ids) {
                    native.roster -= ben
                    throw MarmotKitException.MemberNotInGroup("group", ben)
                }
                native.remove(listOf(cleo), SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben, cleo)))
            assertEquals(listOf(listOf(ana, ben, cleo), listOf(ana, cleo)), native.calls.toList())
            assertNotRemoved(controller, listOf("Ana"), R.string.toast_group_member_change_unconfirmed)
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
     * Answers a removal with [disposition] and an unchanged member list. Both people return under an unconfirmed
     * message, and the next change in the queue reads the list again and sends only its own person.
     */
    private fun assertKeptRemovalStaysUnconfirmed(disposition: SendAcceptDispositionFfi) =
        removing(listOf(ana, ben, cleo)) { native, controller ->
            native.onRemove = { native.remove(emptyList(), disposition) }
            assertFalse(controller.removeSelectedMembers(listOf(ana, ben)))
            assertEquals(listOf(listOf(ana, ben)), native.calls.toList())
            assertEquals(listOf("alice", ana, ben, cleo), controller.presentedMembers.map { it.memberIdHex })
            assertNotRemoved(controller, listOf("Ana", "Ben"), R.string.toast_group_member_change_unconfirmed)
            val reads = native.reads
            native.onRemove = { native.remove(it) }
            assertTrue(controller.removeMember(controller.members.single { it.memberIdHex == cleo }))
            assertEquals("the queue still doubts the list", reads + 1, native.reads)
            assertEquals(listOf(listOf(ana, ben), listOf(cleo)), native.calls.toList())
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
