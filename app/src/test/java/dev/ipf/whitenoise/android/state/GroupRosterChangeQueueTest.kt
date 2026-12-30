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
    private val owner = GroupRosterQueueOwner("alice", "group", memberChanges = 1)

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

    /** One selection of 40 people is one entry and one call, apart from the single removals and invite around it. */
    @Test
    fun aSelectedRemovalIsOneEntryAndNeverSharesItsCall() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val calls = mutableListOf<List<OptimisticGroupRosterMutation>>()
            val invite = OptimisticGroupRosterMutation.Invite(listOf("ellis"))
            val bob = OptimisticGroupRosterMutation.Remove("bob")
            val selected = OptimisticGroupRosterMutation.RemoveSelected(List(40) { "member-$it" })
            val carol = OptimisticGroupRosterMutation.Remove("carol")
            val dee = OptimisticGroupRosterMutation.Remove("dee")
            val changes = listOf(invite, bob, selected, carol, dee)
            val running =
                changes.map { change ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        queue.submit(owner, change) { turn, _ ->
                            calls.add(turn.mutations)
                            release.await()
                            GroupRosterChangeResult(turn.mutations.map { it != selected })
                        }
                    }
                }
            try {
                assertEquals(changes, queue.pending(owner))
            } finally {
                release.complete(Unit)
            }
            assertEquals(listOf(true, true, false, true, true), running.map { it.await() })
            assertEquals(listOf(listOf(invite), listOf(bob), listOf(selected), listOf(carol, dee)), calls)
        }

    /** A selection waiting behind another change is dropped when the queue clears and never runs. */
    @Test
    fun clearingAnActivationDropsAWaitingSelectedRemoval() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val invite = OptimisticGroupRosterMutation.Invite(listOf("ellis"))
            val running =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, invite) { _, _ ->
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val selected = OptimisticGroupRosterMutation.RemoveSelected(listOf("bob", "carol"))
            val waiting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, selected) { _, _ -> error("old activation ran") }
                }
            queue.clear()
            assertFalse(waiting.await())
            assertTrue(queue.pending(owner).isEmpty())
            release.complete(Unit)
            assertTrue(running.await())
        }

    /** A person counts as being invited only in the asking account's groups, and only until the invite settles. */
    @Test
    fun groupsInvitingIsScopedToTheMemberAndAccountLifetime() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val invite = OptimisticGroupRosterMutation.Invite(listOf("Bob"))
            val lanes =
                listOf(
                    owner.copy(groupIdHex = "GROUP"),
                    owner.copy(accountRef = "carol", groupIdHex = "other-account"),
                    owner.copy(memberChanges = 2, groupIdHex = "other-lifetime"),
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
                assertEquals(setOf("group"), queue.groupsInviting("alice", 1, "bob"))
                assertTrue(queue.groupsInviting("alice", 1, "dee").isEmpty())
            } finally {
                release.complete(Unit)
            }
            running.forEach { assertTrue(it.await()) }
            assertTrue(queue.groupsInviting("alice", 1, "bob").isEmpty())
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

    /** Ends one account's work and checks that its old results stay isolated and other accounts keep theirs. */
    @Test
    fun clearingAnAccountDropsItsWaitingWorkAndCannotSettleItsNextLifetime() =
        runBlocking {
            val queue = GroupRosterChangeQueue()
            val release = CompletableDeferred<Unit>()
            val bob = OptimisticGroupRosterMutation.Remove("bob")
            val carol = OptimisticGroupRosterMutation.Remove("carol")
            val other = owner.copy(accountRef = "zoe")
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, bob, onAdmitted = {}) { _, _ ->
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(owner, carol, onAdmitted = {}) { _, _ -> error("ended account's change ran") }
                }
            val otherFirst =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(other, bob, onAdmitted = {}) { _, _ ->
                        release.await()
                        GroupRosterChangeResult(listOf(true))
                    }
                }
            val otherSecond =
                async(start = CoroutineStart.UNDISPATCHED) {
                    queue.submit(other, carol, onAdmitted = {}) { _, _ -> GroupRosterChangeResult(listOf(true)) }
                }
            val newOwner = owner.copy(memberChanges = 3)
            try {
                queue.clear("alice")
                assertFalse(second.await())
                assertTrue(queue.pending(owner).isEmpty())
                assertEquals(listOf(bob, carol), queue.pending(other))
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
            assertTrue(otherFirst.await())
            assertTrue(otherSecond.await())
        }
}
