package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

internal val ANA = "a1".repeat(32)
internal val BEN = "b2".repeat(32)
internal val CLEO = "c3".repeat(32)
internal val DEE = "d4".repeat(32)

/** One change to one person, with the words for its end: [done] when a relay has it, [failed] when it failed. */
internal enum class MemberChange(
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

/** The listed person with [id]. */
internal fun ConversationController.person(id: String) = members.single { it.memberIdHex == id }

/** How many changes of any kind reached native. */
internal val ScriptedRosterNative.changes: Int get() = calls.size + roleCalls.size

/** Answers every change with [disposition], and lists it on this device when [shown]. */
internal fun ScriptedRosterNative.answer(
    disposition: SendAcceptDispositionFfi,
    shown: Boolean,
) {
    onRemove = { ids -> remove(ids, disposition, stillListed = if (shown) emptyList() else ids) }
    onRole = { id, admin -> setRole(id, admin, disposition, shown) }
}

/**
 * Ends every change in [failure] instead of a reply, after [before]. This device lists the change when [shown], as it
 * does for a removal that MDK took and for a role that a relay has.
 */
internal fun ScriptedRosterNative.fail(
    failure: MarmotKitException,
    shown: Boolean,
    before: () -> Unit = {},
) {
    onRemove = { ids ->
        if (shown) remove(ids, SendAcceptDispositionFfi.COMPLETION_UNKNOWN)
        before()
        throw failure
    }
    onRole = { id, admin ->
        if (shown) setRole(id, admin)
        before()
        throw failure
    }
}

/** Ends every change without a reply. This device lists the change when [shown]. */
internal fun ScriptedRosterNative.loseReply(
    shown: Boolean,
    before: () -> Unit = {},
) = fail(MarmotKitException.Runtime("private"), shown, before)

/** Runs [body] for alice, who shares the group with Ana and Cleo and with Ben, the other admin. */
internal fun changing(body: suspend CoroutineScope.(ScriptedRosterNative, ConversationController) -> Unit) =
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

/** Runs [change] while every question about the group's state is answered with Continue or, unless [proceed], Wait. */
internal suspend fun <T> CoroutineScope.answeringQuestions(
    state: WhiteNoiseAppState,
    proceed: Boolean,
    change: suspend () -> T,
): T {
    val user =
        launch {
            while (true) {
                state.groupChangeConfirmations.pending?.answer(proceed)
                delay(1)
            }
        }
    return try {
        change()
    } finally {
        user.cancelAndJoin()
    }
}

/** Asserts one confirmation with [title] and no error beside it. */
internal fun assertDone(
    controller: ConversationController,
    title: Int,
    message: String = "",
) {
    assertEquals(message, AppText.Resource(title), controller.appState.transientNotice?.title)
    assertEquals(message, TransientNoticeKind.Confirmation, controller.appState.transientNotice?.kind)
    assertNull(message, controller.appState.toast)
}

/** Asserts one error with [title] and no notice beside it. */
internal fun assertFailed(
    controller: ConversationController,
    title: Int,
    message: String = "",
) {
    assertNull(message, controller.appState.transientNotice)
    assertEquals(message, AppText.Resource(title), controller.appState.toast?.title)
}

/**
 * Asserts the notice that Chat info also shows while a change is waiting. It has no action, so it offers no Retry, and
 * there is neither an error nor a success message beside it.
 */
internal fun assertStillSending(controller: ConversationController) {
    assertNull("an error would call the change failed", controller.appState.toast)
    assertNull(controller.lastMutationError)
    val notice = checkNotNull(controller.appState.transientNotice)
    assertEquals(AppText.Resource(R.string.group_pending_commit_sending_title), notice.title)
    assertEquals(AppText.Resource(R.string.group_pending_commit_sending_body), notice.detail)
    assertEquals(TransientNoticeKind.Information, notice.kind)
    assertEquals(ConversationNoticeDestination("alice", "group"), notice.conversation)
}
