package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1835 / #1840: reaction window during roster hydration and optimistic reaction intent conflation. */
class CanAcceptReactionTest {
    @Test
    fun acceptsPositiveMembershipSeedBeforeLiveRosterHydrates() =
        assertTrue(acceptsReaction(membersVerified = false, isSelfMember = false, seededSelfMember = true))

    @Test
    fun rejectsVerifiedRemovalDespitePositiveSeed() {
        assertFalse(acceptsReaction(membersVerified = true, isSelfMember = false, seededSelfMember = true))
    }

    @Test
    fun rejectsLocalSelfLeaveDespitePositiveSeed() {
        assertFalse(
            acceptsReaction(membersVerified = false, isSelfMember = false, seededSelfMember = true, selfLeft = true),
        )
    }

    @Test
    fun rejectsUnknownMembershipAndMissingAccount() {
        assertFalse(acceptsReaction(membersVerified = false, isSelfMember = false, seededSelfMember = false))
        assertFalse(acceptsReaction(accountRef = null))
    }

    @Test
    fun rejectsTerminalGroupStates() {
        assertFalse(acceptsReaction(unrecoverable = true))
        assertFalse(acceptsReaction(disbanding = true))
        assertFalse(acceptsReaction(disbanded = true))
    }

    @Test
    fun latestReactionIntentRendersImmediately() {
        val optimistic = linkedMapOf("intent" to OptimisticReactionChange(TARGET, "👍", add = true))
        assertTrue(renderTallies(optimistic).single().mine)
        optimistic["intent"] = OptimisticReactionChange(TARGET, "👍", add = false)
        assertTrue(renderTallies(optimistic).isEmpty())
    }

    @Test
    fun rapidOppositeReactionIntentsConflateBeforeCommit() =
        runTest {
            val conflator = ReactionIntentConflator()
            val commits = mutableListOf<Boolean>()
            val first = conflator.submit(KEY, desiredMine = true)
            val drain = startDrain(conflator, settleDelayMillis = 1L) { commits += it }
            assertTrue(first.shouldDrain)
            assertFalse(conflator.submit(KEY, desiredMine = false).shouldDrain)
            val outcome = drain.await() as ReactionIntentDrainOutcome.Settled
            assertTrue(commits.isEmpty())
            assertFalse(outcome.mutated)
            assertFalse(outcome.finalMine)
        }

    @Test
    fun supersededReactionFailureSettlesLatestIntentWithoutError() =
        runTest {
            val conflator = ReactionIntentConflator()
            val commitStarted = CompletableDeferred<Unit>()
            val releaseFailure = CompletableDeferred<Unit>()
            conflator.submit(KEY, desiredMine = true)
            val drain =
                startDrain(conflator) {
                    commitStarted.complete(Unit)
                    releaseFailure.await()
                    error("superseded")
                }
            commitStarted.await()
            assertFalse(conflator.submit(KEY, desiredMine = false).shouldDrain)
            releaseFailure.complete(Unit)
            val outcome = drain.await() as ReactionIntentDrainOutcome.Settled
            assertFalse(outcome.finalMine)
            assertFalse(outcome.mutated)
        }

    @Test
    fun inFlightReactionCommitConvergesToTheNewestIntent() =
        runTest {
            val conflator = ReactionIntentConflator()
            val addStarted = CompletableDeferred<Unit>()
            val releaseAdd = CompletableDeferred<Unit>()
            val commits = mutableListOf<Boolean>()
            conflator.submit(KEY, desiredMine = true)
            val drain =
                startDrain(conflator) { desiredMine ->
                    commits += desiredMine
                    if (desiredMine) {
                        addStarted.complete(Unit)
                        releaseAdd.await()
                    }
                }
            addStarted.await()
            assertFalse(conflator.submit(KEY, desiredMine = false).shouldDrain)
            releaseAdd.complete(Unit)
            val outcome = drain.await() as ReactionIntentDrainOutcome.Settled
            assertEquals(listOf(true, false), commits)
            assertFalse(outcome.finalMine)
            assertTrue(outcome.mutated)
        }

    @Test
    fun busyReactionMutationRetriesWithoutSurfacingFailure() =
        runTest {
            var attempts = 0
            val result =
                retryBusyReactionMutation(retryDelayMillis = 0L) {
                    if (++attempts < 3) throw MarmotKitException.RuntimeBusy()
                    "committed"
                }
            assertEquals("committed", result)
            assertEquals(3, attempts)
        }

    @Test
    fun confirmedEchoPrunesOnlyItsMatchingOptimisticOverlay() {
        val optimistic =
            linkedMapOf(
                "mine" to OptimisticReactionChange(TARGET, "👍", add = true),
                "other" to OptimisticReactionChange(TARGET, "🔥", add = true),
            )
        val confirmed = mapOf(TARGET to mapOf("👍" to setOf(ACCOUNT.uppercase()), "🔥" to setOf("another-account")))
        val confirmedKeys = confirmedOptimisticReactionKeys(ACCOUNT, optimistic, confirmed, references = null)
        assertEquals(setOf("mine"), confirmedKeys)
        confirmedKeys.forEach(optimistic::remove)
        assertEquals(setOf("other"), optimistic.keys)
        val confirmedTally =
            reactionTalliesForSenders(ACCOUNT, confirmed.getValue(TARGET), optimistic.values)
                .single { it.emoji == "👍" }
        assertEquals(1, confirmedTally.count)
        assertTrue("the authoritative tally remains after overlay pruning", confirmedTally.mine)
    }

    private fun CoroutineScope.startDrain(
        conflator: ReactionIntentConflator,
        settleDelayMillis: Long = 0L,
        commit: suspend (Boolean) -> Unit,
    ) = async(start = CoroutineStart.UNDISPATCHED) {
        drainReactionIntent(KEY, conflator, initialMine = false, settleDelayMillis = settleDelayMillis, commit = commit)
    }

    private fun acceptsReaction(
        accountRef: String? = "acct",
        membersVerified: Boolean = true,
        isSelfMember: Boolean = true,
        seededSelfMember: Boolean = false,
        selfLeft: Boolean = false,
        unrecoverable: Boolean = false,
        disbanding: Boolean = false,
        disbanded: Boolean = false,
    ): Boolean =
        canAcceptReaction(
            accountRef = accountRef,
            membersVerified = membersVerified,
            isSelfMember = isSelfMember,
            seededSelfMember = seededSelfMember,
            selfLeft = selfLeft,
            unrecoverable = unrecoverable,
            disbanding = disbanding,
            disbanded = disbanded,
        )

    private fun renderTallies(optimistic: Map<String, OptimisticReactionChange>) =
        reactionTalliesForSenders(
            ACCOUNT,
            emptyMap(),
            optimistic.values,
        )

    private companion object {
        const val ACCOUNT = "abcdef"
        const val TARGET = "message-id"
        val KEY = TARGET to "👍"
    }
}
