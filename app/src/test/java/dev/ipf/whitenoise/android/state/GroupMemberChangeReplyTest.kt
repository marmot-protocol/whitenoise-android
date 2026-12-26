package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a change to one person says once MDK has answered, for removing them and for every change of an admin role.
 * Only a published change is done. MDK shows any other on this device at once and sends it later by itself, and the
 * scripted group does the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupMemberChangeReplyTest {
    private val unconfirmed =
        listOf(SendAcceptDispositionFfi.COMPLETION_UNKNOWN, SendAcceptDispositionFfi.ACCEPTED_PENDING)

    /** The ways a change ends unconfirmed after MDK took it. */
    private val unconfirmedEndings: List<ScriptedRosterNative.() -> Unit> =
        listOf(
            { answer(SendAcceptDispositionFfi.COMPLETION_UNKNOWN, shown = true) },
            { answer(SendAcceptDispositionFfi.ACCEPTED_PENDING, shown = true) },
            { loseReply(shown = true) },
        )

    /** A relay has the change, so each one says that it is done. */
    @Test
    fun aPublishedChangeIsDone() =
        everyChange { change, native, controller ->
            assertTrue("$change", change.run(controller))
            assertEquals("$change", 1, native.changes)
            assertDone(controller, change.done)
        }

    /** The reply alone decides, whether or not this device already shows the change, and nothing is sent twice. */
    @Test
    fun aChangeNoRelayHasConfirmedIsStillBeingSent() {
        for (disposition in unconfirmed) {
            for (shown in listOf(true, false)) {
                everyChange { change, native, controller ->
                    native.answer(disposition, shown)
                    assertFalse("$change $disposition shown=$shown", change.run(controller))
                    assertEquals("$change $disposition shown=$shown", 1, native.changes)
                    assertStillSending(controller)
                }
            }
        }
    }

    /** MDK took the change before its reply was lost, as this device shows, so it may still go out. */
    @Test
    fun aLostReplyIsStillBeingSentWhenThisDeviceShowsTheChange() =
        everyChange { change, native, controller ->
            native.loseReply(shown = true)
            assertFalse("$change", change.run(controller))
            assertEquals("$change", 1, native.changes)
            assertStillSending(controller)
        }

    /** Nothing changed on this device, so the change failed and can be tried again. */
    @Test
    fun aFailureWithNothingChangedIsReportedAsFailed() =
        everyChange { change, native, controller ->
            native.loseReply(shown = false)
            assertFalse("$change", change.run(controller))
            assertEquals("$change", 1, native.changes)
            assertFailed(controller, change.failed)
        }

    /** MDK refuses a missing member before it takes anything. The person is out of the group, so nothing is waiting. */
    @Test
    fun aPersonWhoJustLeftNeedsNoRemovalAndCannotGetARole() =
        changing { native, controller ->
            native.onRemove = {
                native.roster -= ANA
                throw MarmotKitException.MemberNotInGroup("group", ANA)
            }
            assertTrue(MemberChange.REMOVE.run(controller))
            assertDone(controller, R.string.toast_member_removed)
            controller.appState.clearTransientNotice()
            native.onRole = { _, _ ->
                native.roster -= CLEO
                throw MarmotKitException.MemberNotInGroup("group", CLEO)
            }
            assertFalse(controller.setMemberAdmin(controller.person(CLEO), admin = true))
            assertFailed(controller, R.string.toast_couldnt_update_admin)
        }

    /** MDK can give a change up later, so the next one reads the group first and finds it as everyone else sees it. */
    @Test
    fun theNextChangeReadsTheGroupAgainAfterAnUnconfirmedOne() {
        for (change in listOf(MemberChange.REMOVE, MemberChange.MAKE_ADMIN, MemberChange.REMOVE_ADMIN)) {
            changing { native, controller ->
                native.answer(SendAcceptDispositionFfi.COMPLETION_UNKNOWN, shown = true)
                assertFalse("$change", change.run(controller))
                native.roster = listOf("alice", ANA, BEN, CLEO)
                native.admins = listOf("alice", BEN)
                native.answer(SendAcceptDispositionFfi.PUBLISHED, shown = true)
                val reads = native.reads
                assertTrue("$change", controller.removeMember(controller.person(CLEO)))
                assertEquals("$change: the group is read before the next call", reads + 1, native.reads)
                assertEquals("$change", listOf("alice", ANA, BEN), controller.members.map { it.memberIdHex })
                assertEquals("$change", listOf("alice", BEN), controller.group.admins)
            }
        }
    }

    /** An invite that waits for the removal goes out in its own turn, as it does after a published removal. */
    @Test
    fun anInviteWaitingBehindAnUnconfirmedRemovalStillGoesOut() =
        changing { native, controller ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            native.onRemove = { ids ->
                entered.complete(Unit)
                release.await()
                native.remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
            }
            val removal = async { MemberChange.REMOVE.run(controller) }
            entered.await()
            val invite = async(start = CoroutineStart.UNDISPATCHED) { controller.inviteMembers(listOf(DEE)) }
            assertTrue("the invite waits for the removal", native.invited.isEmpty())
            release.complete(Unit)
            assertFalse(removal.await())
            assertTrue(invite.await())
            assertEquals(listOf(listOf(DEE)), native.invited.toList())
            assertEquals(listOf("alice", BEN, CLEO, DEE), controller.members.map { it.memberIdHex })
            assertNull(controller.appState.toast)
        }

    /** Removals that wait together are sent in one call, so one notice covers them. */
    @Test
    fun removalsSentTogetherAreStillBeingSentWithOneNotice() =
        changing { native, controller ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            native.onRemove = { ids ->
                entered.complete(Unit)
                release.await()
                native.remove(ids)
            }
            val first = async { controller.removeMember(controller.person(CLEO)) }
            entered.await()
            val waiting =
                listOf(ANA, BEN).map { id ->
                    async(start = CoroutineStart.UNDISPATCHED) { controller.removeMember(controller.person(id)) }
                }
            native.onRemove = { ids ->
                first.await()
                native.remove(ids, SendAcceptDispositionFfi.ACCEPTED_PENDING)
            }
            release.complete(Unit)
            assertTrue(first.await())
            val before = checkNotNull(controller.appState.transientNotice).id
            assertEquals(listOf(false, false), waiting.map { it.await() })
            assertEquals(listOf(listOf(CLEO), listOf(ANA, BEN)), native.calls.toList())
            assertStillSending(controller)
            assertEquals(before + 1, controller.appState.transientNotice?.id)
        }

    /** Both halves of a transfer are published, so it is done. */
    @Test
    fun aPublishedTransferIsDone() =
        changing { native, controller ->
            assertTrue(controller.transferAdmin(controller.person(ANA)))
            assertEquals(listOf(ANA to true, "alice" to false), native.roleCalls.toList())
            assertDone(controller, R.string.toast_admin_transferred)
        }

    /** MDK refuses the step-down while the grant is waiting, so the transfer stops there and nothing has failed. */
    @Test
    fun aTransferStopsWhileTheGrantIsStillBeingSent() {
        for (ending in unconfirmedEndings) {
            changing { native, controller ->
                native.ending()
                assertFalse(controller.transferAdmin(controller.person(ANA)))
                assertEquals(listOf(ANA to true), native.roleCalls.toList())
                assertStillSending(controller)
            }
        }
    }

    /** The new admin is known to everyone, but the old one only has stepped down on this device. */
    @Test
    fun aTransferIsNotDoneWhileTheStepDownIsStillBeingSent() {
        for (ending in unconfirmedEndings) {
            changing { native, controller ->
                native.onRole = { id, admin -> native.setRole(id, admin).also { native.ending() } }
                assertFalse(controller.transferAdmin(controller.person(ANA)))
                assertEquals(listOf(ANA to true, "alice" to false), native.roleCalls.toList())
                assertStillSending(controller)
            }
        }
    }

    /** A grant that failed ends the transfer, and a failed step-down says that only the grant went through. */
    @Test
    fun aTransferThatFailsSaysWhichHalfFailed() {
        changing { native, controller ->
            native.loseReply(shown = false)
            assertFalse(controller.transferAdmin(controller.person(ANA)))
            assertEquals(listOf(ANA to true), native.roleCalls.toList())
            assertFailed(controller, R.string.toast_couldnt_update_admin)
        }
        changing { native, controller ->
            native.onRole = { id, admin -> native.setRole(id, admin).also { native.loseReply(shown = false) } }
            assertFalse(controller.transferAdmin(controller.person(ANA)))
            assertEquals(listOf(ANA to true, "alice" to false), native.roleCalls.toList())
            assertFailed(controller, R.string.toast_granted_but_couldnt_step_down)
        }
    }

    /** A profile makes someone an admin by its own call, and the notice it returns follows the same rule. */
    @Test
    fun makingSomeoneAnAdminFromTheirProfileFollowsTheSameRule() {
        promoting(R.string.toast_admin_added) { answer(SendAcceptDispositionFfi.PUBLISHED, shown = true) }
        val sending = R.string.group_pending_commit_sending_title
        for (disposition in unconfirmed) {
            promoting(sending) { answer(disposition, shown = true) }
            promoting(sending) { answer(disposition, shown = false) }
        }
        promoting(sending) { loseReply(shown = true) }
        promoting(null) { loseReply(shown = false) }
    }

    /** Makes Ana an admin from a profile after [script], and expects a notice titled [title] or else an error. */
    private fun promoting(
        title: Int?,
        script: ScriptedRosterNative.() -> Unit,
    ) = changing { native, controller ->
        native.script()
        val state = controller.appState
        val notice = state.promoteProfileInGroup(ANA, "group")
        assertEquals(listOf(ANA to true), native.roleCalls.toList())
        assertEquals(title?.let { AppText.Resource(it) }, notice?.title)
        assertSame("the sheet shows the one notice there is", notice, state.transientNotice)
        when (title) {
            null -> assertFailed(controller, R.string.toast_couldnt_update_admin)
            R.string.group_pending_commit_sending_title -> assertStillSending(controller)
            else -> assertDone(controller, title)
        }
    }

    /** Runs [body] once for each kind of change, each in a fresh group. */
    private fun everyChange(body: suspend (MemberChange, ScriptedRosterNative, ConversationController) -> Unit) =
        MemberChange.entries.forEach { change -> changing { native, controller -> body(change, native, controller) } }

    /** Runs [body] for alice, who shares the group with Ana and Cleo and with Ben, the other admin. */
    private fun changing(body: suspend CoroutineScope.(ScriptedRosterNative, ConversationController) -> Unit) =
        runBlocking {
            val native = ScriptedRosterNative(listOf("alice", ANA, BEN, CLEO))
            native.admins = listOf("alice", BEN)
            val controller = readyQueuedRemovalController(native.runtime(), native.roster)
            try {
                withTimeout(10_000) {
                    assertTrue(controller.refreshManagementState())
                    body(native, controller)
                }
            } finally {
                controller.onCleared()
            }
        }

    /** Asserts one confirmation with [title] and no error beside it. */
    private fun assertDone(
        controller: ConversationController,
        title: Int,
    ) {
        assertEquals(AppText.Resource(title), controller.appState.transientNotice?.title)
        assertEquals(TransientNoticeKind.Confirmation, controller.appState.transientNotice?.kind)
        assertNull(controller.appState.toast)
    }

    /** Asserts one error with [title] and no notice beside it. */
    private fun assertFailed(
        controller: ConversationController,
        title: Int,
    ) {
        assertEquals(AppText.Resource(title), controller.appState.toast?.title)
        assertNull(controller.appState.transientNotice)
    }

    /**
     * Asserts the notice that Chat info also shows while a change is waiting. It has no action, so it offers no Retry,
     * and there is neither an error nor a success message beside it.
     */
    private fun assertStillSending(controller: ConversationController) {
        assertNull("an error would call the change failed", controller.appState.toast)
        assertNull(controller.lastMutationError)
        val notice = checkNotNull(controller.appState.transientNotice)
        assertEquals(AppText.Resource(R.string.group_pending_commit_sending_title), notice.title)
        assertEquals(AppText.Resource(R.string.group_pending_commit_sending_body), notice.detail)
        assertEquals(TransientNoticeKind.Information, notice.kind)
        assertEquals(ConversationNoticeDestination("alice", "group"), notice.conversation)
    }

    private companion object {
        val ANA = "a1".repeat(32)
        val BEN = "b2".repeat(32)
        val CLEO = "c3".repeat(32)
        val DEE = "d4".repeat(32)

        /** How many changes of any kind reached native. */
        val ScriptedRosterNative.changes: Int get() = calls.size + roleCalls.size

        /** Answers every change with [disposition], and lists it on this device when [shown]. */
        fun ScriptedRosterNative.answer(
            disposition: SendAcceptDispositionFfi,
            shown: Boolean,
        ) {
            onRemove = { ids -> remove(ids, disposition, stillListed = if (shown) emptyList() else ids) }
            onRole = { id, admin -> setRole(id, admin, disposition, shown) }
        }

        /** Ends every change without a reply, after MDK took it and this device lists it when [shown]. */
        fun ScriptedRosterNative.loseReply(shown: Boolean) {
            onRemove = { ids ->
                if (shown) remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
                throw MarmotKitException.Runtime("private")
            }
            onRole = { id, admin ->
                if (shown) setRole(id, admin, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
                throw MarmotKitException.Runtime("private")
            }
        }

        /** The listed person with [id]. */
        fun ConversationController.person(id: String) = members.single { it.memberIdHex == id }
    }

    /** One change to one person, with the words for its end: [done] when a relay has it, [failed] when it failed. */
    private enum class MemberChange(
        val done: Int,
        val failed: Int,
        val run: suspend (ConversationController) -> Boolean,
    ) {
        REMOVE(
            R.string.toast_member_removed,
            R.string.toast_couldnt_remove_member,
            { it.removeMember(it.person(ANA)) },
        ),
        MAKE_ADMIN(
            R.string.toast_admin_added,
            R.string.toast_couldnt_update_admin,
            { it.setMemberAdmin(it.person(ANA), admin = true) },
        ),
        REMOVE_ADMIN(
            R.string.toast_admin_removed,
            R.string.toast_couldnt_update_admin,
            { it.setMemberAdmin(it.person(BEN), admin = false) },
        ),
        STEP_DOWN(
            R.string.toast_admin_removed,
            R.string.toast_couldnt_update_admin,
            { it.stepDownAsAdmin() },
        ),
    }
}
