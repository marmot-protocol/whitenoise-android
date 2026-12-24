package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupRosterChangeQueueTest {
    private val owner = GroupRosterQueueOwner("alice", "group", runtimeGeneration = 1, activationGeneration = 1)

    /** Checks that adjacent removals share a native call while each original caller receives its own outcome. */
    @Test
    fun consecutiveWaitingRemovalsShareACallAndKeepTheirOwnOutcomes() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val calls = mutableListOf<List<OptimisticGroupRosterMutation>>()
            val bob = OptimisticGroupRosterMutation.Remove("bob")
            val carol = OptimisticGroupRosterMutation.Remove("carol")
            val dee = OptimisticGroupRosterMutation.Remove("dee")
            val invite = OptimisticGroupRosterMutation.Invite(listOf("ellis"))
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, bob, onAdmitted = {}) { changes, waited ->
                        assertFalse(waited)
                        calls.add(changes.mutations)
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, carol, onAdmitted = {}) { changes, waited ->
                        assertTrue(waited)
                        calls.add(changes.mutations)
                        GroupRosterChangeResult(listOf(false, true))
                    }
                }
            val third =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, dee, onAdmitted = {}) { _, _ -> error("batched removal ran again") }
                }
            val last =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(
                        owner,
                        invite,
                        onAdmitted = { assertEquals(listOf(bob, carol, dee, invite), queue.pending(owner)) },
                    ) { changes, waited ->
                        assertTrue(waited)
                        calls.add(changes.mutations)
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            try {
                assertEquals(listOf(listOf(bob)), calls)
            } finally {
                release.complete(Unit)
            }
            assertTrue(first.await())
            assertFalse(second.await())
            assertTrue(third.await())
            assertTrue(last.await())
            assertEquals(listOf(listOf(bob), listOf(carol, dee), listOf(invite)), calls)
            assertTrue(queue.pending(owner).isEmpty())
        }

    /** A person counts as being invited only in the asking activation's groups, and only until the invite settles. */
    @Test
    fun groupsInvitingIsScopedToTheMemberAndActivation() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val invite = OptimisticGroupRosterMutation.Invite(listOf("Bob"))
            val lanes =
                listOf(
                    owner.copy(groupIdHex = "GROUP"),
                    owner.copy(accountRef = "carol", groupIdHex = "other-account"),
                    owner.copy(runtimeGeneration = 2, groupIdHex = "other-runtime"),
                    owner.copy(activationGeneration = 2, groupIdHex = "other-activation"),
                )
            val running =
                lanes.map { lane ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        queue.submit(lane, invite) { _, _ ->
                            release.await()
                            GroupRosterChangeResult(listOf(true))
                        }
                    }
                }
            try {
                assertEquals(setOf("group"), queue.groupsInviting("alice", 1, 1, "bob"))
                assertTrue(queue.groupsInviting("alice", 1, 1, "dee").isEmpty())
            } finally {
                release.complete(Unit)
            }
            running.forEach { assertTrue(it.await()) }
            assertTrue(queue.groupsInviting("alice", 1, 1, "bob").isEmpty())
        }

    /** Cancels a waiting recipient without changing the handed-off or retained recipients. */
    @Test
    fun cancellationRemovesOnlyTheMatchingUnstartedInviteTarget() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val active = OptimisticGroupRosterMutation.Invite(listOf("bob"))
            val retained = OptimisticGroupRosterMutation.Invite(listOf("dee"))
            val cancellable = OptimisticGroupRosterMutation.Invite(listOf("carol", "dee"))
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, active, onAdmitted = {}) { turn, _ ->
                        assertEquals(active, turn.handoffInvite())
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, cancellable, onAdmitted = {}) { changes, _ ->
                        assertEquals(listOf(retained), changes.mutations)
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            try {
                assertFalse(queue.cancelPendingInvite(owner, "BOB"))
                assertTrue(queue.cancelPendingInvite(owner, "CAROL"))
                assertEquals(listOf(active, retained), queue.pending(owner))
            } finally {
                release.complete(Unit)
            }
            assertTrue(first.await())
            assertTrue(second.await())
        }

    /** Releases the old executor after starting the new activation and checks that old results stay isolated. */
    @Test
    fun clearingAnActivationDropsWaitingWorkAndCannotSettleTheNewActivation() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val bob = OptimisticGroupRosterMutation.Remove("bob")
            val carol = OptimisticGroupRosterMutation.Remove("carol")
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, bob, onAdmitted = {}) { _, _ ->
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, carol, onAdmitted = {}) { _, _ -> error("old activation ran") }
                }
            val newOwner = owner.copy(activationGeneration = 3)
            try {
                queue.clear()
                assertFalse(second.await())
                assertTrue(queue.pending(owner).isEmpty())
                val confirmed =
                    queue.submit(newOwner, carol, onAdmitted = {}) { _, waited ->
                        GroupRosterChangeResult(listOf(!waited))
                    }
                assertTrue(confirmed)
            } finally {
                release.complete(Unit)
            }
            assertTrue(first.await())
            assertTrue(queue.pending(newOwner).isEmpty())
        }
}
