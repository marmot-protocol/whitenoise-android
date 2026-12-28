package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What the group read again after a change without a reply may and may not establish. This device can show the change
 * because MDK took it, because someone else made it, or because the person is gone. The answer can also arrive when its
 * account is no longer on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupMemberChangeReadbackTest {
    /** A rejected snapshot cannot confirm a promotion when every later read is overtaken or fails. */
    @Test
    fun anOvertakenRoleNeverConfirmsAPromotion() {
        for (unreadable in listOf(false, true)) {
            listed { native, controller, chats ->
                var reads = 0
                native.loseReply(shown = true, before = {
                    native.onRead = {
                        reads++
                        if (unreadable && reads > 1) native.readable = false
                        native.makeAdmin("%064x".format(reads))
                        if (reads == MAX_ROSTER_AUTHORITY_READS || unreadable) native.admins -= ANA
                        chats.foldGroupRecordForTest(native.state().details.group)
                    }
                })
                val state = controller.appState
                assertNull(state.promoteProfileInGroup(ANA, "group"))
                assertEquals(if (unreadable) 2 else MAX_ROSTER_AUTHORITY_READS, reads)
                assertFalse(ANA in adminsInChatList(chats))
                assertNull(state.transientNotice)
                assertEquals(AppText.Resource(R.string.toast_couldnt_update_admin), state.toast?.title)
            }
        }
    }

    /** Everything MDK refuses a change of members or roles with, each before it takes the change. */
    private val refusals =
        listOf(
            MarmotKitException.GroupCatchingUp("group"),
            MarmotKitException.GroupCommitUndelivered("group"),
            MarmotKitException.GroupCommitPending("group"),
            MarmotKitException.NotGroupAdmin("group"),
            MarmotKitException.NotAdmin("group", "member"),
            MarmotKitException.AlreadyAdmin("group", "member"),
            MarmotKitException.MemberNotInGroup("group", "member"),
            MarmotKitException.WouldRemoveLastAdmin("group"),
            MarmotKitException.AdminCannotSelfRemove("group"),
            MarmotKitException.GroupDisbanding("group"),
            MarmotKitException.GroupRemoved("group"),
            MarmotKitException.UnknownGroup("group"),
            MarmotKitException.UnknownAccount("alice"),
            MarmotKitException.AccountUnlinked("alice"),
        )

    /** The ways the account leaves the screen while an answer is on its way. */
    private val departures: Map<String, WhiteNoiseAppState.() -> Unit> =
        mapOf(
            "account switch" to { replaceActiveAccountForTest("bob") },
            "account switch and back" to { visitAnotherAccountForTest() },
            "sign-out" to { signOutInProgress = true },
            "wipe" to { wipeInProgress = true },
        )

    /** The ways the chat list learns of a newer group while it is bound to the same visit. */
    private val overtakings: Map<String, ScriptedRosterNative.(ChatsController, String) -> Unit> =
        mapOf(
            "an update" to { chats, person ->
                makeAdmin(person)
                chats.foldGroupRecordForTest(state().details.group)
            },
            "a reconnect" to { chats, person ->
                val joins = person !in roster
                makeAdmin(person)
                chats.installGroupRecordSnapshot(mapOf("group" to state().details.group))
                if (joins) chats.memberCacheByGroup += "group" to people()
            },
        )

    /** Every change that a screen offers for one person, with the call behind it. */
    private val everyCall: Map<String, suspend (ConversationController) -> Any?> =
        MemberChange.entries.associate { change -> change.name to change.run } +
            mapOf(
                "TRANSFER" to { it.transferAdmin(it.person(ANA)) },
                "MAKE_ADMIN_FROM_PROFILE" to { it.appState.promoteProfileInGroup(ANA, "group") },
            )

    /**
     * Another admin made the change that shows here, so a change MDK refused is never on its way. The person is as the
     * user wanted them, except for whoever asked to step down. Where MDK asks first, Continue finds that the group has
     * changed and sends nothing.
     */
    @Test
    fun aRefusedChangeIsNeverStillBeingSent() {
        for (refusal in refusals) {
            for (change in MemberChange.entries) {
                changing { native, controller ->
                    native.fail(refusal, shown = true)
                    val message = "$change ${refusal.javaClass.simpleName}"
                    val done = answeringQuestions(controller.appState, proceed = true) { change.run(controller) }
                    assertEquals(message, change == MemberChange.REMOVE && !asksFirst(refusal), done)
                    if (done) {
                        assertDone(controller, change.done, message)
                    } else {
                        assertFailed(controller, change.failed, message)
                    }
                }
            }
        }
    }

    /** A profile makes someone an admin by its own call, which ends the same way. */
    @Test
    fun aRefusedPromotionFromAProfileIsNeverStillBeingSent() {
        for (refusal in refusals) {
            changing { native, controller ->
                native.fail(refusal, shown = true)
                val state = controller.appState
                val notice = answeringQuestions(state, proceed = true) { state.promoteProfileInGroup(ANA, "group") }
                if (refusal is MarmotKitException.AlreadyAdmin) {
                    assertEquals(state.transientNotice, notice)
                    assertDone(controller, R.string.toast_admin_added)
                } else {
                    assertNull(refusal.javaClass.simpleName, notice)
                    assertFailed(controller, R.string.toast_couldnt_update_admin, refusal.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * Everyone has the grant and the step-down was refused, or the admin chose to wait with it. Another admin took the
     * account's role meanwhile, so it shows here all the same.
     */
    @Test
    fun aTransferWhoseStepDownWasRefusedSaysThatOnlyTheGrantWentThrough() {
        for (refusal in refusals) {
            for (proceed in listOf(true, false)) {
                changing { native, controller ->
                    native.onRole = { id, admin ->
                        native.setRole(id, admin).also { native.fail(refusal, shown = true) }
                    }
                    val message = "${refusal.javaClass.simpleName} proceed=$proceed"
                    val done =
                        answeringQuestions(controller.appState, proceed) {
                            controller.transferAdmin(controller.person(ANA))
                        }
                    assertFalse(message, done)
                    assertFailed(controller, R.string.toast_granted_but_couldnt_step_down, message)
                }
            }
        }
    }

    /** Without the account in the group its missing role says nothing about the step-down, which nobody will send. */
    @Test
    fun aRemovedAccountHasNotSteppedDown() =
        changing { native, controller ->
            native.onRole = { _, _ ->
                native.roster -= "alice"
                native.admins -= "alice"
                throw MarmotKitException.Runtime("private")
            }
            assertFalse(controller.stepDownAsAdmin())
            assertFailed(controller, R.string.toast_couldnt_update_admin)
        }

    /** The same for someone else: an admin list that still names them is no proof once they left. */
    @Test
    fun aPersonWhoLeftWasNotMadeAnAdmin() =
        changing { native, controller ->
            native.onRole = { _, _ ->
                native.roster -= ANA
                native.admins += ANA
                throw MarmotKitException.Runtime("private")
            }
            assertNull(controller.appState.promoteProfileInGroup(ANA, "group"))
            assertFailed(controller, R.string.toast_couldnt_update_admin)
        }

    /** A step-down failure belongs to the visit that requested it, even after returning to that account. */
    @Test
    fun stepDownFailureAfterReturningNamesTheAccountAndGroup() {
        assertRoleFailureAfterReturning(transfer = false, grantLanded = false)
    }

    /** A failed grant must not be reported as a partial transfer. */
    @Test
    fun transferFailureAfterReturningNamesTheAccountAndGroup() {
        assertRoleFailureAfterReturning(transfer = true, grantLanded = false)
    }

    /** Once the grant succeeds, the warning must say that only the step-down failed. */
    @Test
    fun partialTransferAfterReturningKeepsTheGrant() {
        assertRoleFailureAfterReturning(transfer = true, grantLanded = true)
    }

    /** Hold the failing native operation until a new visit to the same account has started. */
    private fun assertRoleFailureAfterReturning(
        transfer: Boolean,
        grantLanded: Boolean,
    ) = changing { native, controller ->
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        native.onRole = { id, admin ->
            if (grantLanded && admin) {
                native.setRole(id, admin)
            } else {
                entered.complete(Unit)
                resume.await()
                throw MarmotKitException.Runtime("synthetic")
            }
        }
        val result =
            async {
                if (transfer) controller.transferAdmin(controller.person(ANA)) else controller.stepDownAsAdmin()
            }
        entered.await()
        val state = controller.appState
        try {
            state.visitAnotherAccountForTest()
        } finally {
            resume.complete(Unit)
        }
        assertFalse(result.await())
        val title =
            if (grantLanded) R.string.toast_granted_but_couldnt_step_down else R.string.toast_couldnt_update_admin
        assertEquals(AppText.Resource(title), state.toast?.title)
        val detail = AppText.Resource(R.string.toast_member_change_check_group, listOf("Test Group", "alice"))
        assertEquals(detail, state.toast?.detail)
        assertEquals(grantLanded, ANA in native.admins)
        assertTrue("alice" in native.admins)
        assertEquals(if (grantLanded) 2 else 1, native.roleCalls.size)
        assertNull(controller.lastMutationError)
        assertNull(state.transientNotice)
        state.clearToast()
        assertNull(state.toast)
    }

    /** A late readback never posts a notice into a new visit. Hidden errors must name their account. */
    @Test
    fun anAnswerReadAfterTheAccountLeftTheScreenSaysNothing() {
        for ((name, call) in everyCall) {
            for ((departure, leave) in departures) {
                for (shown in listOf(true, false)) {
                    changing { native, controller ->
                        native.loseReply(shown, before = { native.onRead = { controller.appState.leave() } })
                        call(controller)
                        assertNoConversationFeedback(controller, "$name, $departure during the readback, shown=$shown")
                    }
                }
            }
        }
    }

    /** The reply itself can come too late as well, for a change that is done and for one that is still being sent. */
    @Test
    fun aReplyAfterTheAccountLeftTheScreenSaysNothing() {
        for ((name, call) in everyCall) {
            for ((departure, leave) in departures) {
                for (disposition in SendAcceptDispositionFfi.entries) {
                    changing { native, controller ->
                        native.onRemove = { ids ->
                            native.remove(ids, disposition).also { controller.appState.leave() }
                        }
                        native.onRole = { id, admin ->
                            native.setRole(id, admin, disposition).also { controller.appState.leave() }
                        }
                        call(controller)
                        assertNoConversationFeedback(controller, "$name, $departure before the $disposition reply")
                    }
                }
            }
        }
    }

    /** The chat shows the role it has just read, so Step down and Transfer are not offered again. */
    @Test
    fun theChatShowsTheRoleItReadAfterALostReply() {
        changing { native, controller ->
            native.loseReply(shown = true)
            assertTrue(controller.stepDownAsAdmin())
            assertDone(controller, R.string.toast_admin_removed)
            assertEquals(listOf(BEN), controller.group.admins)
            assertFalse(controller.isSelfAdmin)
        }
        changing { native, controller ->
            native.loseReply(shown = true)
            assertFalse(controller.transferAdmin(controller.person(ANA)))
            assertFailed(controller, R.string.toast_granted_but_couldnt_step_down)
            assertEquals(listOf("alice", BEN, ANA), controller.group.admins)
        }
    }

    /** The chat list shows the role a profile has just read, so the profile does not offer the group again. */
    @Test
    fun theChatListShowsTheRoleAProfileReadAfterALostReply() =
        listed { native, controller, chats ->
            assertFalse(ANA in adminsInChatList(chats))
            native.loseReply(shown = true)
            controller.appState.promoteProfileInGroup(ANA, "group")
            assertDone(controller, R.string.toast_admin_added)
            assertTrue(ANA in adminsInChatList(chats))
        }

    /**
     * The list learns of a newer group while the answer is on its way, however that happens. The answer is old by then,
     * so the list keeps the newer roles and people, also when the group keeps changing.
     */
    @Test
    fun theChatListKeepsANewerGroupThanTheOneReadAfterALostReply() {
        for ((name, call) in everyCall) {
            for ((news, overtake) in overtakings) {
                for (changes in listOf(1, 3, MAX_ROSTER_AUTHORITY_READS + 1)) {
                    listed { native, controller, chats ->
                        native.loseReply(shown = true, before = {
                            native.whileRead(times = changes) { person -> native.overtake(chats, person) }
                        })
                        call(controller)
                        assertListed(native, chats, "$name, $news, $changes changes")
                    }
                }
            }
        }
    }

    /**
     * The same when only the people changed, which the group's record does not show. A list that holds them gives them
     * up. One that holds nobody at that moment has nothing to give up, and one that was bound again reads them later.
     */
    @Test
    fun anAnswerWithFormerPeopleIsNotListed() {
        val update: (ChatsController) -> Unit = { chats ->
            chats.foldGroupRecordForTest(chats.groupRecordsById.getValue("group").copy())
        }
        val news =
            listOf(
                Triple("an update", true, update),
                Triple("an update while the list holds nobody", false, update),
                Triple("a rebind while the list holds nobody", false) { chats: ChatsController ->
                    chats.bindLifetime.advance()
                },
            )
        for ((what, held, arrive) in news) {
            listed { native, controller, chats ->
                if (!held) chats.memberCacheByGroup -= "group"
                val initial = controller.members
                val reads = native.reads
                native.roster += DEE
                var duringRetry = emptyList<String>()
                native.onRead = {
                    if (native.reads == reads + 1) {
                        native.roster -= CLEO
                        arrive(chats)
                    } else {
                        duringRetry = controller.members.map { it.memberIdHex }
                    }
                }
                assertTrue(what, controller.refreshRosterAuthority())
                assertEquals(what, initial.map { it.memberIdHex }, duringRetry)
                assertEquals(what, native.roster, controller.members.map { it.memberIdHex })
                assertListed(native, chats, what)
            }
        }
        for ((name, call) in everyCall) {
            for ((what, held, arrive) in news) {
                listed { native, controller, chats ->
                    native.loseReply(shown = false, before = {
                        if (!held) chats.memberCacheByGroup -= "group"
                        native.whileRead(times = 1) {
                            native.roster -= CLEO
                            arrive(chats)
                        }
                    })
                    call(controller)
                    assertListed(native, chats, "$name, $what")
                }
            }
        }
    }

    /** Chat Info cannot publish stale rights or overwrite newer list members while it retries. */
    @Test
    fun chatInfoRetriesAfterANewerListRoster() =
        listed { native, controller, chats ->
            val initial = controller.members
            val rights = controller.managementState
            val reads = native.reads
            native.roster += DEE
            native.admins -= "alice"
            native.onRead = {
                if (native.reads == reads + 1) {
                    native.roster -= CLEO
                    native.admins += "alice"
                    chats.list(native)
                } else {
                    assertEquals(initial, controller.members)
                    assertSame(rights, controller.managementState)
                    assertEquals(native.roster, chats.peopleInChatList())
                }
            }
            assertTrue(controller.refreshManagementState())
            assertEquals(reads + 2, native.reads)
            assertEquals(native.roster, controller.members.map { it.memberIdHex })
            assertEquals(native.state().managementState, controller.managementState)
            assertListed(native, chats, "Chat Info")
        }

    /** Exhausting the retry budget must leave the conversation's last verified roster and rights intact. */
    @Test
    fun repeatedListUpdatesNeverInstallAnOvertakenRoster() =
        listed { native, controller, chats ->
            val initial = controller.members
            val rights = controller.managementState
            val reads = native.reads
            native.roster -= CLEO
            native.admins -= "alice"
            native.whileRead(MAX_ROSTER_AUTHORITY_READS) { person ->
                native.makeAdmin(person)
                chats.foldGroupRecordForTest(native.state().details.group)
            }
            assertFalse(controller.refreshRosterAuthority())
            assertEquals(MAX_ROSTER_AUTHORITY_READS, native.reads - reads)
            assertEquals(initial, controller.members)
            assertSame(rights, controller.managementState)
        }

    /** Leaving and returning while a read is in flight ends its authority, even when the same list is attached. */
    @Test
    fun aChangedVisitCannotRetryTheRosterRead() =
        listed { native, controller, _ ->
            val initial = controller.members
            val reads = native.reads
            native.roster -= CLEO
            native.onRead = { controller.appState.visitAnotherAccountForTest() }
            assertFalse(controller.refreshRosterAuthority())
            assertEquals(reads + 1, native.reads)
            assertEquals(initial, controller.members)
        }

    /**
     * News of another chat is no reason to miss the role. While the list holds no people of this group it cannot tell
     * the two apart, so the group is read again.
     */
    @Test
    fun theRoleIsListedAlthoughAnotherChatChangedMeanwhile() {
        for (held in listOf(true, false)) {
            listed { native, controller, chats ->
                val other = native.state().details.let { it.copy(group = it.group.copy(groupIdHex = "other")) }
                chats.applyChatListRow(UiOtherFixtures.chatListRow("other", "Other Group"))
                chats.applyProfileGroupDetails("alice", other)
                native.loseReply(shown = true, before = {
                    if (!held) chats.memberCacheByGroup -= "group"
                    native.whileRead(times = 1) { chats.foldGroupRecordForTest(other.group.copy(description = "New")) }
                })
                controller.appState.promoteProfileInGroup(ANA, "group")
                assertDone(controller, R.string.toast_admin_added)
                assertTrue("held=$held", ANA in adminsInChatList(chats))
                assertListed(native, chats, "held=$held, after news of another chat")
            }
        }
    }

    /** Alice went away and came back, and her new chat list already knows more than the answer to her first visit. */
    @Test
    fun anAnswerForAnEarlierVisitIsNotListed() {
        for ((name, call) in everyCall) {
            listed { native, controller, _ ->
                val state = controller.appState
                val later = chatList(state, native)
                try {
                    native.loseReply(shown = true, before = {
                        native.whileRead(times = 1) { person ->
                            state.visitAnotherAccountForTest()
                            native.makeAdmin(person)
                            later.list(native)
                            state.attachChatsController(later)
                        }
                    })
                    call(controller)
                    assertNoConversationFeedback(controller, "$name: the answer came for an earlier visit")
                    assertListed(native, later, "$name, after the switches")
                } finally {
                    later.onCleared()
                }
            }
        }
    }

    /** Whether the app answers [refusal] with its question about the state of the group. */
    private fun asksFirst(refusal: MarmotKitException): Boolean =
        refusal is MarmotKitException.GroupCatchingUp || refusal is MarmotKitException.GroupCommitUndelivered

    /** Runs [body] beside a chat list that shows the test group with its people. */
    private fun listed(body: suspend (ScriptedRosterNative, ConversationController, ChatsController) -> Unit) =
        changing { native, controller ->
            val state = controller.appState
            val chats = chatList(state, native)
            state.attachChatsController(chats)
            try {
                chats.list(native)
                body(native, controller, chats)
            } finally {
                state.attachChatsController(null)
                chats.onCleared()
            }
        }

    /** A chat list that reads the people of a group from [native] when it holds none. */
    private fun chatList(
        state: WhiteNoiseAppState,
        native: ScriptedRosterNative,
    ) = ChatsController(state, "alice") { _, _ -> native.people() }

    /** The people of the group as the chat list keeps them. */
    private fun ScriptedRosterNative.people() = applyAuthoritativeGroupDetails(state().details).members

    /** Shows the group in this list as [native] holds it now. */
    private fun ChatsController.list(native: ScriptedRosterNative) {
        applyChatListRow(UiOtherFixtures.chatListRow("group", "Test Group"))
        applyProfileGroupDetails("alice", native.state().details)
    }

    /** Someone else makes [person] an admin, and adds them first when they are not in the group. */
    private fun ScriptedRosterNative.makeAdmin(person: String) {
        if (person !in roster) roster += person
        admins = (admins + person).distinct()
    }

    /** Runs [action] with a new person before each of the next [times] reads returns. */
    private fun ScriptedRosterNative.whileRead(
        times: Int,
        action: (person: String) -> Unit,
    ) {
        val people = (listOf(CLEO, DEE, BEN) + (1..times).map { "%064x".format(it) }).take(times).iterator()
        onRead = { if (people.hasNext()) action(people.next()) }
    }

    /** Asserts that [chats] shows the group as [native] holds it now, and that no read of its people is left open. */
    private fun assertListed(
        native: ScriptedRosterNative,
        chats: ChatsController,
        message: String,
    ) {
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(message, native.admins, adminsInChatList(chats))
        assertEquals(message, native.roster, chats.peopleInChatList())
        assertFalse(message, chats.memberFetches.isInFlight("group"))
    }

    /** The people of the test group as the chat list holds them, or null when it has to read them. */
    private fun ChatsController.peopleInChatList(): List<String>? = memberCacheByGroup["group"]?.map { it.memberIdHex }

    /** The admins of the test group as the chat list holds them. */
    private fun adminsInChatList(chats: ChatsController): List<String> = chats.groupRecordsById.getValue("group").admins

    /** A former visit cannot publish conversational feedback. A hidden failure must identify its account. */
    private fun assertNoConversationFeedback(
        controller: ConversationController,
        message: String,
    ) {
        assertNull(message, controller.appState.transientNotice)
        // The account-wide queue still owns failures when the confirming account is out of view.
        controller.appState.toast?.let { failure ->
            val detail = failure.detail as AppText.Resource
            assertEquals(message, R.string.toast_member_change_check_group, detail.resId)
            assertEquals(message, "alice", detail.args.last())
        }
    }
}
