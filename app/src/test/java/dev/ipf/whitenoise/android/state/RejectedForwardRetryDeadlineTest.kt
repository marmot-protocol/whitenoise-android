package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): Retry checks a text's deadline before it reports a
 * token MDK rejected, so a forward whose queued message was rejected and whose source then expired says it expired,
 * while a message MDK already took still counts as sent.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RejectedForwardRetryDeadlineTest {
    /** A queued message that timed out, was rejected, then outlived its source reports Expired on the first Retry. */
    @Test
    fun aRejectedQueuedForwardReportsExpiredOnRetryOnceItsSourceExpires() =
        runTest {
            var now = 50uL
            val transport = queuedTransport()
            val session = textSession(transport) { now }
            session.start()
            advanceUntilIdle()
            assertEquals(ForwardFailureStage.PublishTimeout, session.onlyTargetStage())
            val (_, _, token) = transport.admissionTokens.single()
            transport.tokenStatuses[token] = LocalSendStatusFfi.Rejected
            now = 100uL
            session.retryFailed()
            advanceUntilIdle()
            assertEquals(
                "a rejected message whose source expired must report the deadline",
                ForwardFailureStage.Expired,
                session.onlyTargetStage(),
            )
            assertEquals("Retry must not admit the expired text again", 1, transport.admissionsOf(TARGET, 0))
        }

    /** A queued message MDK took after its wait timed out still counts as sent on Retry, past its source's deadline. */
    @Test
    fun aQueuedForwardMdkTookStillCountsAsSentAfterItsSourceExpires() =
        runTest {
            var now = 50uL
            val transport = queuedTransport()
            val session = textSession(transport) { now }
            session.start()
            advanceUntilIdle()
            assertEquals(ForwardFailureStage.PublishTimeout, session.onlyTargetStage())
            transport.releaseQueued()
            now = 100uL
            session.retryFailed()
            advanceUntilIdle()
            assertEquals(ForwardOperationPhase.Completed, session.state.value.phase)
            assertEquals(1, transport.admissionsOf(TARGET, 0))
        }

    /** A transport whose only message MDK admits and then holds at Queued, past the session's wait. */
    private fun queuedTransport() =
        RecordingForwardTransport(
            scriptedOutcomeOnce = mutableMapOf(TARGET to ScriptedAdmission.HoldQueued),
            scriptedMessageIndex = 0,
        )

    /** A one-target forward of a text whose source expires at second 100, read against [clock]. */
    private fun CoroutineScope.textSession(
        transport: ForwardTransport,
        clock: () -> ULong,
    ) = ForwardSession(
        scope = this,
        messages = listOf(ForwardMessagePayload.Text("source", "m1", "words", expiresAtSeconds = 100uL)),
        targetGroupIds = listOf(TARGET),
        transport = transport,
        clockSeconds = clock,
    )

    /** The failure stage of this one-target session's only destination. */
    private fun ForwardSession.onlyTargetStage(): ForwardFailureStage? {
        val target = state.value.targets.single()
        return target.failureStage
    }

    private companion object {
        const val TARGET = "target"
    }
}
