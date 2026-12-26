package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupQueuedRemovalAuthorityTest {
    private val invitee = "cc".repeat(32)

    /** Holds the first removal and verifies the immediate roster, ordered batch and invite settlement. */
    @Test
    fun confirmedRemovalsAndInviteProjectWhileTheFirstRemovalIsHeldInNative() =
        runBlocking {
            val pendingRemovalId = "bb".repeat(32)
            val nativeEntered = CompletableDeferred<List<String>>()
            val releaseFirst = CompletableDeferred<Unit>()
            val nativeCalls = CopyOnWriteArrayList<List<String>>()
            val invited = CopyOnWriteArrayList<List<String>>()
            val initialRoster = listOf("alice", pendingRemovalId, "carol", "dan")
            val runtime =
                heldRemovalRuntime(initialRoster, invited) { targets ->
                    nativeCalls += targets
                    if (nativeEntered.complete(targets)) releaseFirst.await()
                }
            val controller = readyQueuedRemovalController(runtime, initialRoster)
            val first = async { controller.removeMember(rosterTarget(pendingRemovalId)) }
            try {
                assertEquals(listOf(pendingRemovalId), withTimeout(5_000) { nativeEntered.await() })
                assertEquals(listOf("alice", "carol", "dan"), controller.presentedMembers.map { it.memberIdHex })
                assertFalse(
                    withTimeout(5_000) {
                        controller.inviteMembers(listOf(pendingRemovalId), onAdmitted = { error("Removal is pending") })
                    },
                )
                val second =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.removeMember(rosterTarget("carol"))
                    }
                val third = async(start = CoroutineStart.UNDISPATCHED) { controller.removeMember(rosterTarget("dan")) }
                val invite = async(start = CoroutineStart.UNDISPATCHED) { controller.inviteMembers(listOf(invitee)) }
                assertEquals(listOf(listOf(pendingRemovalId)), nativeCalls.toList())
                assertTrue(invited.isEmpty())
                val rowsWhileHeld =
                    controller.presentedMembers.map { it.memberIdHex } to controller.pendingInviteMemberRefs
                releaseFirst.complete(Unit)
                withTimeout(5_000) {
                    assertTrue("the first confirmed removal reached and returned from native", first.await())
                    assertTrue(second.await())
                    assertTrue(third.await())
                    assertTrue(invite.await())
                }
                assertEquals(
                    "confirmed changes must be visible while the first native call is held",
                    listOf("alice") to listOf(invitee),
                    rowsWhileHeld,
                )
                assertEquals(listOf(listOf(pendingRemovalId), listOf("carol", "dan")), nativeCalls.toList())
                assertEquals(listOf(listOf(invitee)), invited.toList())
                assertEquals(listOf("alice", invitee), controller.members.map { it.memberIdHex })
                assertTrue(controller.pendingInviteMemberRefs.isEmpty())
            } finally {
                releaseFirst.complete(Unit)
                controller.onCleared()
            }
        }

    /** A Details refresh may supersede a queued turn's read, but cannot supply that turn's authority. */
    @Test
    fun queuedRemovalReadsAgainAfterDetailsSupersedesItsAuthorityRead() =
        runBlocking {
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val queuedReadEntered = CompletableDeferred<Unit>()
            val releaseQueuedRead = CompletableDeferred<Unit>()
            val nativeCalls = CopyOnWriteArrayList<List<String>>()
            val reads = AtomicInteger()
            val runtime =
                heldRemovalRuntime(
                    initialRoster = listOf("alice", "bob", "carol"),
                    invited = mutableListOf(),
                    beforeSnapshot = {
                        if (reads.incrementAndGet() == 1) {
                            queuedReadEntered.complete(Unit)
                            releaseQueuedRead.await()
                        }
                    },
                ) { targets ->
                    nativeCalls += targets
                    if (firstEntered.complete(Unit)) releaseFirst.await()
                }
            val controller = readyQueuedRemovalController(runtime, listOf("alice", "bob", "carol"))
            try {
                withTimeout(5_000) {
                    val first = async { controller.removeMember(rosterTarget("bob")) }
                    firstEntered.await()
                    val queued =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            controller.removeMember(rosterTarget("carol"))
                        }
                    releaseFirst.complete(Unit)
                    queuedReadEntered.await()
                    assertTrue(first.await())
                    assertEquals(listOf(listOf("bob")), nativeCalls.toList())
                    // This is the same refresh invoked after a committed roster change by mounted Details.
                    assertTrue(controller.refreshManagementState())
                    releaseQueuedRead.complete(Unit)
                    assertTrue("the queued removal must obtain its own fresh authority", queued.await())
                }
                assertEquals(3, reads.get())
                assertEquals(listOf(listOf("bob"), listOf("carol")), nativeCalls.toList())
                assertEquals(listOf("alice"), controller.members.map { it.memberIdHex })
            } finally {
                releaseFirst.cancel()
                releaseQueuedRead.cancel()
                controller.onCleared()
            }
        }
}

/** A roster member named only by [id]. */
internal fun rosterTarget(id: String) = AppGroupMemberRecordFfi(memberIdHex = id, account = null, local = false)

/** Pauses the first removal and uses synthetic authoritative snapshots for later turns. */
internal fun heldRemovalRuntime(
    initialRoster: List<String>,
    invited: MutableList<List<String>>,
    beforeSnapshot: suspend () -> Unit = {},
    beforeReply: suspend (List<String>) -> Unit,
): AppMarmotRuntime {
    val delegated = invitationFailureRuntime(IllegalStateException("synthetic"), mutableListOf()).marmot
    var roster = initialRoster

    fun result() =
        testGroupMutationResult(roster, listOf("alice"), "alice", "alice").also {
            it.details.group = memberAdministrationTestGroup()
            it.details.mlsState = it.details.mlsState.copy(groupIdHex = "group")
        }
    val native =
        object : MarmotInterface by delegated {
            override suspend fun removeMembersDetailed(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
            ): GroupMutationResultFfi {
                check(accountRef == "alice" && groupIdHex == "group")
                beforeReply(memberRefs.toList())
                roster = roster.filterNot { it in memberRefs }
                return result()
            }

            override suspend fun groupConversationSnapshot(
                accountRef: String,
                groupIdHex: String,
            ): GroupConversationSnapshotFfi {
                check(accountRef == "alice" && groupIdHex == "group")
                beforeSnapshot()
                val state = result()
                return GroupConversationSnapshotFfi(state.details, state.managementState)
            }

            override suspend fun inviteMembersWithPlan(
                accountRef: String,
                groupIdHex: String,
                memberRefs: List<String>,
                initialAdminRefs: List<String>,
            ): InviteMembersWithPlanResultFfi {
                check(accountRef == "alice" && groupIdHex == "group" && initialAdminRefs.isEmpty())
                invited += memberRefs
                roster += memberRefs
                return result().asTestPlanInviteResult(memberRefs)
            }
        }
    return AppMarmotRuntime("held-remove-test", native)
}
