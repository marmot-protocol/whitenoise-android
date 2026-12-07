package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemberResyncTest {
    private class Recorder(
        val preflightPasses: Boolean = true,
        val role: Boolean? = false,
        val removed: Boolean = true,
        val readded: Boolean = true,
    ) {
        val calls = mutableListOf<String>()

        fun steps() =
            MemberResyncSteps(
                preflight = { preflightPasses.also { calls += "preflight" } },
                role = { role.also { calls += "role" } },
                remove = { removed.also { calls += "remove" } },
                awaitRemovalSent = { calls += "await" },
                readd = { asAdmin -> readded.also { calls += "readd:$asAdmin" } },
            )
    }

    @Test
    fun resyncRemovesWaitsThenReinvitesWithTheSameRole() =
        runTest {
            val member = Recorder(role = false)
            assertTrue(runMemberResync(member.steps()))
            assertEquals(listOf("preflight", "role", "remove", "await", "readd:false"), member.calls)

            val admin = Recorder(role = true)
            assertTrue(runMemberResync(admin.steps()))
            assertEquals("readd:true", admin.calls.last())
        }

    @Test
    fun failedPreflightCommitsNothing() =
        runTest {
            val recorder = Recorder(preflightPasses = false)
            assertFalse(runMemberResync(recorder.steps()))
            assertEquals(listOf("preflight"), recorder.calls)
        }

    @Test
    fun memberGoneAfterPreflightCommitsNothing() =
        runTest {
            val recorder = Recorder(role = null)
            assertFalse(runMemberResync(recorder.steps()))
            assertEquals(listOf("preflight", "role"), recorder.calls)
        }

    @Test
    fun failedRemovalNeverInvites() =
        runTest {
            val recorder = Recorder(removed = false)
            assertFalse(runMemberResync(recorder.steps()))
            assertEquals(listOf("preflight", "role", "remove"), recorder.calls)
        }

    @Test
    fun failedInviteAfterRemovalReportsFailure() =
        runTest {
            val recorder = Recorder(readded = false)
            assertFalse(runMemberResync(recorder.steps()))
            assertEquals("readd:false", recorder.calls.last())
        }

    @Test
    fun pendingCommitWaitStopsOnceTheCommitIsSent() =
        runTest {
            var reads = 0
            assertTrue(awaitNoPendingCommit(attempts = 5, intervalMillis = 1_000) { ++reads < 3 })
            assertEquals(3, reads)
            assertEquals(2_000L, currentTime)
        }

    @Test
    fun pendingCommitWaitIsBounded() =
        runTest {
            var reads = 0
            assertFalse(awaitNoPendingCommit(attempts = 4, intervalMillis = 1_000) { reads++ >= 0 })
            assertEquals(4, reads)
            assertEquals(3_000L, currentTime)
        }

    @Test
    fun failedPendingCommitReadLeavesTheDecisionToTheInvite() =
        runTest {
            assertTrue(awaitNoPendingCommit(attempts = 3, intervalMillis = 1_000) { error("read failed") })
            assertEquals(0L, currentTime)
        }

    @Test(expected = CancellationException::class)
    fun pendingCommitWaitPropagatesCancellation() =
        runTest {
            awaitNoPendingCommit(attempts = 3, intervalMillis = 1_000) { throw CancellationException("gone") }
        }

    @Test
    fun chainedActionAdmitsItsOwnStepsAndRefusesOthers() =
        runTest {
            val presentation = ConversationMutationPresentation(ownsPresentation = { true })
            val unrelated = backgroundScope
            val results =
                presentation.runChainIfIdle(emptyList<String>()) {
                    val remove = presentation.runIfIdle("refused") { "remove" }
                    // Between the steps the action is still running, so another coroutine, such as a second sheet's
                    // action, does not carry the chain and is refused.
                    assertTrue(presentation.inFlight)
                    val other = unrelated.async { presentation.runIfIdle("refused") { "other ran" } }.await()
                    listOf(remove, other, presentation.runIfIdle("refused") { "invite" })
                }
            assertEquals(listOf("remove", "refused", "invite"), results)
            assertFalse(presentation.inFlight)
            assertEquals("ran", presentation.runIfIdle("refused") { "ran" })
        }

    @Test
    fun failedChainLeavesTheConversationIdle() =
        runTest {
            val presentation = ConversationMutationPresentation(ownsPresentation = { true })
            val failure = runCatching { presentation.runChainIfIdle(Unit) { error("invite failed") } }
            assertTrue(failure.isFailure)
            assertFalse(presentation.inFlight)
            assertEquals("ran", presentation.runIfIdle("refused") { "ran" })
        }

    @Test
    fun chainOfOneConversationIsRefusedByAnother() =
        runTest {
            val first = ConversationMutationPresentation(ownsPresentation = { true })
            val second = ConversationMutationPresentation(ownsPresentation = { true })
            val nested = first.runChainIfIdle("refused") { second.runIfIdle("second refused") { "second ran" } }
            // Each conversation admits its own actions; a chain in one does not count as one in the other.
            assertEquals("second ran", nested)
            assertFalse(second.inFlight)
        }

    @Test
    fun chainIsRefusedWhileAnotherActionRuns() =
        runTest {
            val presentation = ConversationMutationPresentation(ownsPresentation = { true })
            val nested = presentation.runIfIdle("outer refused") { presentation.runChainIfIdle("refused") { "ran" } }
            assertEquals("refused", nested)
        }
}
