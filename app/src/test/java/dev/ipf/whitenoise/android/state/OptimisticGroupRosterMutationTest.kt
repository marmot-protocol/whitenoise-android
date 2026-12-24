package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticGroupRosterMutationTest {
    @Test
    fun removalProjectsImmediatelyAndRollbackRevealsLatestAuthoritativeRoster() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val releaseCommit = CompletableDeferred<Unit>()
            var authoritative = listOf(member("alice"), member("bob"))
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        tracker.track(OptimisticGroupRosterMutation.Remove("BOB")) {
                            releaseCommit.await()
                            error("rejected")
                        }
                    }
                }
            assertEquals(listOf("alice"), projectedGroupMembers(authoritative, tracker.pending).map { it.memberIdHex })
            assertEquals(1, projectedGroupMembers(authoritative, tracker.pending).size)

            // The overlay applies to MDK's newer roster, not a stale pre-mutation snapshot.
            authoritative = listOf(member("alice"), member("bob"), member("carol"))
            assertEquals(
                listOf("alice", "carol"),
                projectedGroupMembers(authoritative, tracker.pending).map { it.memberIdHex },
            )
            releaseCommit.complete(Unit)
            assertTrue(result.await().isFailure)
            assertTrue(tracker.pending.isEmpty())
            assertEquals(
                listOf("alice", "bob", "carol"),
                projectedGroupMembers(authoritative, tracker.pending).map { it.memberIdHex },
            )
        }

    @Test
    fun adminBadgeChangesWhileCommitIsPendingAndSettlesOnAuthoritativeState() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val releaseCommit = CompletableDeferred<Unit>()
            var authoritativeAdmin = false
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(OptimisticGroupRosterMutation.SetAdmin("bob", admin = true)) {
                        releaseCommit.await()
                        authoritativeAdmin = true
                    }
                }
            assertTrue(projectedGroupAdmin(authoritativeAdmin, "BOB", tracker.pending))
            assertNull(tracker.pendingMembershipActivity)
            releaseCommit.complete(Unit)
            result.await()
            assertTrue(tracker.pending.isEmpty())
            assertTrue(projectedGroupAdmin(authoritativeAdmin, "bob", tracker.pending))
        }

    @Test
    fun failedInviteShowsPendingTargetsOnlyUntilTheAttemptCompletes() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val releaseCommit = CompletableDeferred<Unit>()
            val refs = listOf("bob", "carol")
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        tracker.track(OptimisticGroupRosterMutation.Invite(refs)) {
                            releaseCommit.await()
                            error("offline")
                        }
                    }
                }
            assertEquals(refs, pendingGroupInviteRefs(emptyList(), tracker.pending))
            assertFalse(projectedGroupAdmin(false, "bob", tracker.pending))

            // Once MDK's details include a target, it renders as a member and not also as pending.
            assertEquals(listOf("carol"), pendingGroupInviteRefs(listOf(member("BOB")), tracker.pending))
            releaseCommit.complete(Unit)
            assertTrue(result.await().isFailure)
            assertEquals(emptyList<String>(), pendingGroupInviteRefs(emptyList(), tracker.pending))
        }

    /** Lookups overlap up to their bound, start in the given order, and answer in it whichever finishes first. */
    @Test
    fun inviteLookupsOverlapUpToTheirBoundAndKeepTheGivenOrder() =
        runTest {
            val refs = List(INVITE_LOOKUP_PARALLELISM + 2) { "ref-$it" }
            val answers = refs.associateWith { CompletableDeferred<String>() }
            val started = mutableListOf<String>()
            val resolved =
                backgroundScope.async {
                    canonicalGroupInviteRefs(refs) { ref ->
                        started += ref
                        answers.getValue(ref).await()
                    }
                }
            runCurrent()
            assertEquals(refs.take(INVITE_LOOKUP_PARALLELISM), started)

            refs.reversed().forEach { ref ->
                answers.getValue(ref).complete("id-of-$ref")
                runCurrent()
            }
            assertEquals(refs, started)
            assertEquals(refs.map { "id-of-$it" }, resolved.await())
        }

    /** The earliest failing invitee decides the error even when a later one fails first, and the rest are stopped. */
    @Test
    fun earliestFailingInviteeDecidesTheErrorAndStopsTheOtherLookups() =
        runTest {
            val firstAnswer = CompletableDeferred<String?>()
            var stopped = false
            val resolved =
                backgroundScope.async {
                    runCatching {
                        canonicalGroupInviteRefs(listOf("unknown", "offline", "slow")) { ref ->
                            when (ref) {
                                "unknown" -> firstAnswer.await()
                                "offline" -> error("offline")
                                else ->
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        stopped = true
                                    }
                            }
                        }
                    }
                }
            runCurrent()
            assertFalse(resolved.isCompleted)

            firstAnswer.complete(null)
            runCurrent()
            val error = resolved.await().exceptionOrNull()
            assertEquals("Invalid member reference", (error as IllegalArgumentException).message)
            assertTrue(stopped)
        }

    /** Leaving the screen stops every lookup that is still open. */
    @Test
    fun cancelledInviteLookupsAllStop() =
        runTest {
            var open = 0
            val resolved =
                backgroundScope.launch {
                    canonicalGroupInviteRefs(listOf("ada", "ben", "cleo")) {
                        open++
                        try {
                            awaitCancellation()
                        } finally {
                            open--
                        }
                    }
                }
            runCurrent()
            assertEquals(3, open)
            resolved.cancel()
            runCurrent()
            assertEquals(0, open)
            assertTrue(resolved.isCancelled)
        }

    @Test
    fun inviteReferencesAreCanonicalizedOnceAndDeduplicatedBeforeProjection() =
        runBlocking {
            val resolutions = mutableListOf<String>()
            val canonicalRefs =
                canonicalGroupInviteRefs(listOf(" npub-bob ", "bob-label", "npub-carol", "npub-carol")) { ref ->
                    resolutions += ref
                    when (ref) {
                        "npub-bob", "bob-label" -> "BOB"
                        "npub-carol" -> "carol"
                        else -> null
                    }
                }
            assertEquals(listOf("npub-bob", "bob-label", "npub-carol"), resolutions)
            assertEquals(listOf("BOB", "carol"), canonicalRefs)
            assertEquals(
                listOf("carol"),
                pendingGroupInviteRefs(
                    authoritativeMembers = listOf(member("bob")),
                    mutations = listOf(OptimisticGroupRosterMutation.Invite(canonicalRefs)),
                ),
            )
        }

    @Test
    fun transcriptPendingInviteBelongsToTheSuspendedNativeAttempt() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val release = CompletableDeferred<Unit>()
            val mutation = OptimisticGroupRosterMutation.Invite(listOf("bob", "carol"))
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(mutation) { release.await() }
                }
            val activity = requireNotNull(tracker.pendingMembershipActivity)
            assertEquals(mutation, activity.mutation)
            assertTrue(activity.id.isNotBlank())
            assertEquals(activity.id, tracker.pendingMembershipActivity?.id)
            release.complete(Unit)
            result.await()
            assertNull(tracker.pendingMembershipActivity)
        }

    @Test
    fun anEarlierResultCannotClearOrSettleANewerMembershipAction() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val firstRelease = CompletableDeferred<Unit>()
            val nextRelease = CompletableDeferred<Unit>()
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(OptimisticGroupRosterMutation.Remove("bob")) { firstRelease.await() }
                }
            val oldId = requireNotNull(tracker.pendingMembershipActivity).id
            val next =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(OptimisticGroupRosterMutation.Remove("bob")) { nextRelease.await() }
                }
            val newId = requireNotNull(tracker.pendingMembershipActivity).id
            assertFalse(oldId == newId)
            tracker.settleMembershipActivity(oldId)
            firstRelease.complete(Unit)
            first.await()
            assertEquals(newId, tracker.pendingMembershipActivity?.id)
            nextRelease.complete(Unit)
            next.await()
            assertNull(tracker.pendingMembershipActivity)
        }

    @Test
    fun failedRemovalRestoresOnlyItsRowAfterAnAuthoritativeUpdate() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val releaseFirst = CompletableDeferred<Unit>()
            val releaseLater = CompletableDeferred<Unit>()
            val removeBob = OptimisticGroupRosterMutation.Remove("bob")
            val removeCarol = OptimisticGroupRosterMutation.Remove("carol")
            val invite = OptimisticGroupRosterMutation.Invite(listOf("dee", "ellis"))
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        tracker.track(removeBob) {
                            releaseFirst.await()
                            error("rejected")
                        }
                    }
                }
            val later =
                async(start = CoroutineStart.UNDISPATCHED) { tracker.track(removeCarol) { releaseLater.await() } }
            val invitation =
                async(start = CoroutineStart.UNDISPATCHED) { tracker.track(invite) { releaseLater.await() } }
            try {
                val initial = listOf("alice", "bob", "carol").map(::member)
                assertEquals(listOf("alice"), projectedGroupMembers(initial, tracker.pending).map { it.memberIdHex })
                assertEquals(listOf("dee", "ellis"), pendingGroupInviteRefs(initial, tracker.pending))

                val updated = initial + member("DEe")
                releaseFirst.complete(Unit)
                assertTrue(first.await().isFailure)
                assertEquals(listOf(removeCarol, invite), tracker.pending)
                assertEquals(
                    listOf("alice", "bob", "DEe"),
                    projectedGroupMembers(updated, tracker.pending).map { it.memberIdHex },
                )
                assertEquals(listOf("ellis"), pendingGroupInviteRefs(updated, tracker.pending))
            } finally {
                releaseFirst.complete(Unit)
                releaseLater.complete(Unit)
            }
            later.await()
            invitation.await()
            assertTrue(tracker.pending.isEmpty())
        }

    @Test
    fun inviteAndRemoveProjectInConfirmationOrder() {
        val invite = OptimisticGroupRosterMutation.Invite(listOf("bob", "BOB"))
        val remove = OptimisticGroupRosterMutation.Remove("Bob")
        assertEquals(emptyList<String>(), pendingGroupInviteRefs(emptyList(), listOf(invite, remove)))
        assertEquals(listOf("bob"), pendingGroupInviteRefs(listOf(member("Bob")), listOf(remove, invite)))
    }

    @Test
    fun acceptedInviteStopsShowingPendingWhileOptionalPromotionIsStillSuspended() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            val promotion = CompletableDeferred<Unit>()
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(OptimisticGroupRosterMutation.Invite(listOf("bob"))) {
                        tracker.settleMembershipActivity(tracker.pendingMembershipActivity?.id)
                        promotion.await()
                    }
                }
            assertNull(tracker.pendingMembershipActivity)
            assertEquals(listOf(OptimisticGroupRosterMutation.Invite(listOf("bob"))), tracker.pending)
            promotion.complete(Unit)
            result.await()
            assertTrue(tracker.pending.isEmpty())
        }

    @Test
    fun cancelledMembershipActionClearsFeedbackWithoutRunningTheCallAgain() =
        runBlocking {
            val tracker = OptimisticGroupRosterMutationTracker()
            var calls = 0
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    tracker.track(OptimisticGroupRosterMutation.Remove("bob")) {
                        calls++
                        CompletableDeferred<Unit>().await()
                    }
                }
            result.cancel()
            result.join()
            assertEquals(1, calls)
            assertNull(tracker.pendingMembershipActivity)
            assertTrue(tracker.pending.isEmpty())
        }

    private fun member(id: String) = AppGroupMemberRecordFfi(memberIdHex = id, account = null, local = false)
}
