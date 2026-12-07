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
                    // Another coroutine, such as a second sheet's action, does not carry the chain and is refused.
                    val other = unrelated.async { presentation.runIfIdle("refused") { "other ran" } }.await()
                    listOf(
                        presentation.runIfIdle("refused") { "remove" },
                        presentation.runIfIdle("refused") { "invite" },
                        other,
                    )
                }
            assertEquals(listOf("remove", "invite", "refused"), results)
            assertFalse(presentation.inFlight)
            assertEquals("ran", presentation.runIfIdle("refused") { "ran" })
        }

    @Test
    fun chainIsRefusedWhileAnotherActionRuns() =
        runTest {
            val presentation = ConversationMutationPresentation(ownsPresentation = { true })
            val nested = presentation.runIfIdle("outer refused") { presentation.runChainIfIdle("refused") { "ran" } }
            assertEquals("refused", nested)
        }
}
