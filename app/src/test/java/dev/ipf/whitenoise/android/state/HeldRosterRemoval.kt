package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.GroupCommitDeliveryFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendAcceptDispositionFfi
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
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal const val HELD_ROSTER_ACCOUNT = "alice"
internal const val HELD_ROSTER_OTHER = "zoe"
internal const val HELD_ROSTER_TIMEOUT_MILLIS = 5_000L
private const val HELD_ROSTER_BODY_TIMEOUT_MILLIS = 30_000L
internal const val HELD_ROSTER_SETTLE_MILLIS = 100L
internal const val HELD_ROSTER_POLL_MILLIS = 10L
private const val HELD_ROSTER_SETTLE_POLLS = 10
internal val HELD_ROSTER_INVITEE = "e3".repeat(32)
internal val HELD_ROSTER_MEMBERS = listOf(HELD_ROSTER_ACCOUNT, "bob", "carol")
internal val HELD_ROSTER_BOTH_REMOVALS = listOf(listOf("bob"), listOf("carol"))

/** Starts a teardown and returns the signal that completes it. */
internal typealias TeardownBegin = suspend () -> CompletableDeferred<Unit>

/** Holds bob's removal in native while the confirmed [waiting] change waits for its turn. No run may hang. */
internal fun withHeldRosterRemoval(
    secondFailure: Throwable? = null,
    waiting: suspend ConversationController.() -> Boolean = { removeMember(rosterTarget("carol")) },
    block: suspend HeldRosterRemoval.(second: Deferred<Boolean>) -> Unit,
) = runBlocking {
    val held = HeldRosterRemoval(secondFailure)
    try {
        val first = async { held.controller.removeMember(rosterTarget("bob")) }
        withTimeout(HELD_ROSTER_BODY_TIMEOUT_MILLIS) {
            held.firstEntered.await()
            val second =
                async(start = CoroutineStart.UNDISPATCHED) { held.controller.waiting() }
                    .also { assertFalse("the second change must wait behind the first", it.isCompleted) }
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

/** Test harness holding one roster removal in native while a second roster change waits behind it. */
internal class HeldRosterRemoval(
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

    @Volatile var completedInviteWithoutSummary = false

    /** How often native accepted the waiting change. */
    @Volatile var secondAccepted = 0

    /** What native says about the waiting removal or admin change once it was sent. */
    @Volatile var secondDisposition = SendAcceptDispositionFfi.PUBLISHED

    /** The admins that native's reply to a promotion lists. */
    @Volatile var promotedAdmins = listOf(HELD_ROSTER_ACCOUNT, "carol")

    /** Bob's removal and whatever was sent after it. */
    val sentChanges get() = nativeCalls.size + invited.size + promoted.size
    private val removals =
        heldRemovalRuntime(HELD_ROSTER_MEMBERS, invited, beforeSnapshot = { beforeSnapshot() }) { targets ->
            nativeCalls += targets
            if (firstEntered.complete(Unit)) releaseFirst.await() else refuseSecond()
        }.marmot
    private val native =
        object : MarmotInterface by removals {
            override suspend fun removeMembersDetailed(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
            ): GroupMutationResultFfi {
                val reply = removals.removeMembersDetailed(accountRef, groupIdHex, memberRefs)
                return if (nativeCalls.size == 1) reply else reply.withSecondDisposition()
            }

            override suspend fun promoteAdminDetailed(
                accountRef: String,
                groupIdHex: String,
                memberRef: String,
            ): GroupMutationResultFfi {
                check(accountRef == HELD_ROSTER_ACCOUNT && groupIdHex == "group")
                refuseSecond()
                promoted += memberRef
                val reply =
                    testGroupMutationResult(
                        listOf(HELD_ROSTER_ACCOUNT, "carol"),
                        promotedAdmins,
                        HELD_ROSTER_ACCOUNT,
                        HELD_ROSTER_ACCOUNT,
                    )
                reply.details.group = memberAdministrationTestGroup(promotedAdmins)
                reply.details.mlsState = reply.details.mlsState.copy(groupIdHex = "group")
                return reply.withSecondDisposition()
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
                val withPlan =
                    when {
                        failInvitePlan -> result.copy(plan = failedPlan(memberRefs.single()))
                        completedInviteWithoutSummary ->
                            result.copy(
                                invite = result.invite.copy(summary = null),
                                plan = testPlan(status = AppInvitePlanStatusFfi.COMPLETED, members = emptyList()),
                            )
                        else -> result
                    }
                return if (secondDisposition == SendAcceptDispositionFfi.PUBLISHED) {
                    withPlan
                } else {
                    val baseSummary =
                        withPlan.invite.summary
                            ?: testGroupMutationResult(
                                HELD_ROSTER_MEMBERS,
                                listOf(HELD_ROSTER_ACCOUNT),
                                HELD_ROSTER_ACCOUNT,
                                HELD_ROSTER_ACCOUNT,
                            ).summary
                    val summary = baseSummary.copy(acceptDisposition = secondDisposition)
                    withPlan.copy(invite = withPlan.invite.copy(summary = summary))
                }
            }

            override suspend fun acknowledgeGroupCatchingUp(
                accountRef: String,
                groupIdHex: String,
            ): Boolean = acknowledgements.add(groupIdHex)

            override suspend fun groupCommitDelivery(
                accountRef: String,
                groupIdHex: String,
            ): GroupCommitDeliveryFfi? = null
        }
    val controller =
        readyQueuedRemovalController(AppMarmotRuntime("account-events-test", native), HELD_ROSTER_MEMBERS)
    val appState =
        controller.appState.apply {
            replaceAccounts(accounts + stateBAccount(HELD_ROSTER_OTHER, HELD_ROSTER_OTHER))
        }

    private fun GroupMutationResultFfi.withSecondDisposition(): GroupMutationResultFfi {
        val answered = summary.copy(acceptDisposition = secondDisposition)
        return copy(summary = answered)
    }

    private suspend fun refuseSecond() {
        beforeSecondReply()
        secondFailure?.let {
            if (acknowledgements.isEmpty()) {
                refusals += it
                throw it
            }
        }
        secondAccepted++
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
            appState.accountSession.teardownSuppression.suppressing(HELD_ROSTER_ACCOUNT) { ended.await() }
        }
        return ended
    }

    /** Starts that sign-out once the waiting change is in native, and only then lets native answer. */
    suspend fun beginTeardownBeforeReply(begin: TeardownBegin? = null): CompletableDeferred<Unit> {
        val sending = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        beforeSecondReply = {
            sending.complete(Unit)
            reply.await()
        }
        releaseFirst.complete(Unit)
        withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) { sending.await() }
        return (begin?.invoke() ?: beginTeardown()).also { reply.complete(Unit) }
    }

    /** Runs what the app posts to the main thread, which this test's thread stands in for. */
    suspend fun settleMain() =
        repeat(HELD_ROSTER_SETTLE_POLLS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(HELD_ROSTER_POLL_MILLIS, TimeUnit.MILLISECONDS)
            delay(HELD_ROSTER_POLL_MILLIS)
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
        withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) { reading.await() }
        return read
    }

    /** Lets bob's removal return and waits until MDK's question about the second change is on screen. */
    suspend fun openQuestion(): GroupChangeConfirmation {
        releaseFirst.complete(Unit)
        return withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) {
            while (appState.groupChangeConfirmations.pending == null) delay(HELD_ROSTER_POLL_MILLIS)
            checkNotNull(appState.groupChangeConfirmations.pending)
        }
    }

    /** Withdrawing a question takes one recheck. */
    suspend fun awaitQuestionClosed() =
        withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) {
            while (appState.groupChangeConfirmations.pending != null) delay(HELD_ROSTER_POLL_MILLIS)
        }

    /** Continues past the question and holds the roster read that follows until the result completes. */
    suspend fun continueUntilRosterRead(): CompletableDeferred<Unit> {
        val reading = CompletableDeferred<Unit>()
        val releaseReading = CompletableDeferred<Unit>()
        openQuestion()
        beforeSnapshot = {
            reading.complete(Unit)
            releaseReading.await()
        }
        withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) {
            while (!reading.isCompleted) {
                appState.groupChangeConfirmations.pending?.answer(proceed = true)
                delay(HELD_ROSTER_POLL_MILLIS)
            }
        }
        return releaseReading
    }

    /** Checks that nothing is sent during [teardown], nor after it unless it is refused and the user continues. */
    suspend fun assertPausedThenMadeOnceUnless(
        completes: Boolean,
        second: Deferred<Boolean>,
        teardown: CompletableDeferred<Unit>,
    ) {
        delay(HELD_ROSTER_SETTLE_MILLIS)
        assertFalse(second.isCompleted)
        if (completes) appState.finishSignOut(HELD_ROSTER_ACCOUNT)
        teardown.complete(Unit)
        if (!completes) {
            assertAskedAgainThenMadeOnce(second)
            return
        }
        assertFalse(finish(second))
        settleMain()
        assertEquals(1, refusals.size)
        assertEquals(0, acknowledgements.size)
        assertEquals(0, secondAccepted)
        assertNull(appState.groupChangeConfirmations.pending)
        assertNull(appState.toast)
    }

    /** Checks that a second question opens before any acknowledgement, and that continuing sends one change. */
    suspend fun assertAskedAgainThenMadeOnce(second: Deferred<Boolean>) {
        val again = openQuestion()
        assertEquals(0, acknowledgements.size)
        again.answer(proceed = true)
        assertTrue(finish(second))
        settleMain()
        assertEquals(2, refusals.size)
        assertEquals(1, acknowledgements.size)
        assertEquals(1, secondAccepted)
        assertNull(appState.groupChangeConfirmations.pending)
        assertNull(appState.toast)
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
        return withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) { second.await() }
    }

    /** Checks that the change waits although its turn has come, and is sent after [ended]. */
    suspend fun assertDelayedUntil(
        second: Deferred<Boolean>,
        ended: () -> Unit,
    ) {
        releaseFirst.complete(Unit)
        delay(HELD_ROSTER_SETTLE_MILLIS)
        assertFalse(second.isCompleted)
        assertEquals(listOf(listOf("bob")), nativeCalls.toList())
        ended()
        Snapshot.sendApplyNotifications()
        assertTrue(withTimeout(HELD_ROSTER_TIMEOUT_MILLIS) { second.await() })
        assertEquals(HELD_ROSTER_BOTH_REMOVALS, nativeCalls.toList())
    }

    /** The notice for a change that failed while the other account is in view. */
    fun hiddenFailure(title: Int): ToastMessage {
        val names = listOf("Test Group", appState.accountDisplayNameCached(HELD_ROSTER_ACCOUNT))
        return ToastMessage(
            title = AppText.Resource(title),
            detail = AppText.Resource(R.string.toast_member_change_check_group, names),
        )
    }
}
