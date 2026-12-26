package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the group read again after a change without a reply may and may not establish. This device can show the change
 * because MDK took it, because someone else made it, or because the person is gone. The answer can also arrive when its
 * account is no longer on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupMemberChangeReadbackTest {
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
            "account switch" to { switchActiveAccountForTest("bob") },
            "sign-out" to { signOutInProgress = true },
            "wipe" to { wipeInProgress = true },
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
                    assertEquals(message, change != MemberChange.STEP_DOWN && !asksFirst(refusal), done)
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
                assertNull(refusal.javaClass.simpleName, notice)
                assertFailed(controller, R.string.toast_couldnt_update_admin, refusal.javaClass.simpleName)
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

    /** Whoever left the account sees nothing about it, whatever the group read again then shows. */
    @Test
    fun anAnswerReadAfterTheAccountLeftTheScreenSaysNothing() {
        for ((name, call) in everyCall) {
            for ((departure, leave) in departures) {
                for (shown in listOf(true, false)) {
                    changing { native, controller ->
                        native.loseReply(shown, before = { native.onRead = { controller.appState.leave() } })
                        call(controller)
                        assertSilent(controller, "$name, $departure during the readback, shown=$shown")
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
                        assertSilent(controller, "$name, $departure before the $disposition reply")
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
            assertFalse(controller.stepDownAsAdmin())
            assertStillSending(controller)
            assertEquals(listOf(BEN), controller.group.admins)
            assertFalse(controller.isSelfAdmin)
        }
        changing { native, controller ->
            native.loseReply(shown = true)
            assertFalse(controller.transferAdmin(controller.person(ANA)))
            assertStillSending(controller)
            assertEquals(listOf("alice", BEN, ANA), controller.group.admins)
        }
    }

    /** The chat list shows the role a profile has just read, so the profile does not offer the group again. */
    @Test
    fun theChatListShowsTheRoleAProfileReadAfterALostReply() =
        changing { native, controller ->
            val state = controller.appState
            val chats = ChatsController(state, "alice") { _, _ -> emptyList() }
            state.attachChatsController(chats)
            try {
                chats.applyChatListRow(UiOtherFixtures.chatListRow("group", "Test Group"))
                chats.applyProfileGroupDetails("alice", native.state().details)
                assertFalse(ANA in adminsInChatList(chats))
                native.loseReply(shown = true)
                state.promoteProfileInGroup(ANA, "group")
                assertStillSending(controller)
                assertTrue(ANA in adminsInChatList(chats))
            } finally {
                state.attachChatsController(null)
                chats.onCleared()
            }
        }

    /** Whether the app answers [refusal] with its question about the state of the group. */
    private fun asksFirst(refusal: MarmotKitException): Boolean =
        refusal is MarmotKitException.GroupCatchingUp || refusal is MarmotKitException.GroupCommitUndelivered

    /** The admins of the test group as the chat list holds them. */
    private fun adminsInChatList(chats: ChatsController): List<String> = chats.groupRecordsById.getValue("group").admins

    /** Asserts that neither a notice nor an error was published. */
    private fun assertSilent(
        controller: ConversationController,
        message: String,
    ) {
        assertNull(message, controller.appState.transientNotice)
        assertNull(message, controller.appState.toast)
    }
}
