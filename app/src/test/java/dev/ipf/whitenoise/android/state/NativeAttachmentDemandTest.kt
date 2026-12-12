package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeAttachmentDemandTest {
    @Test
    fun activeTransfersNeverChooseRestart() =
        runTest {
            for (state in ACTIVE_STATES) {
                var requests = 0
                repeat(3) {
                    val result =
                        demand(state, AttachmentDemandIntent.Join, { state.also { requests += 1 } }) {
                            error("An ordinary tap restarted $state")
                        }
                    assertEquals(state, result)
                }
                assertEquals(3, requests)
            }
        }

    @Test
    fun terminalTransfersKeepDeliberateRetry() =
        runTest {
            for (state in TERMINAL_STATES) {
                var retries = 0
                val result =
                    demand(state, AttachmentDemandIntent.Retry, { error("A terminal retry only joined $state") }) {
                        null.also { retries += 1 }
                    }
                assertEquals(null, result)
                assertEquals(1, retries)
            }
        }

    @Test
    fun ordinaryJoinsDoNotRestartTerminalTransfers() =
        runTest {
            for (state in TERMINAL_STATES) {
                repeat(10) {
                    val result =
                        demand(
                            state,
                            AttachmentDemandIntent.Join,
                            { error("Terminal join issued new demand for $state") },
                            { error("Terminal join reset retry budgets for $state") },
                        )
                    assertEquals(state, result)
                }
            }
        }

    @Test
    fun durableRetriesDoNotRearmExistingWork() =
        runTest {
            val existing = AttachmentTransferStateFfi.entries.filter { it != AttachmentTransferStateFfi.NOT_REQUESTED }
            for (state in existing) {
                val result =
                    demand(
                        state,
                        AttachmentDemandIntent.Observe,
                        { error("Durable retry issued explicit demand for $state") },
                        { error("Durable retry restarted $state") },
                    )
                assertEquals(state, result)
            }
            val first =
                demand(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    AttachmentDemandIntent.Observe,
                    { AttachmentTransferStateFfi.QUEUED },
                    { error("First demand used restart") },
                )
            assertEquals(AttachmentTransferStateFfi.QUEUED, first)
        }

    @Test
    fun readyRequestClosesObservationImmediately() =
        runTest {
            val feed = queuedStateTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED)
            awaitNativeAttachment(feed) {
                demand(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    AttachmentDemandIntent.Join,
                    { AttachmentTransferStateFfi.READY },
                    { error("Ready request was restarted") },
                )
            }
            assertEquals(1, feed.closes)
        }

    @Test
    fun terminalRetryObservesFreshAcquisition() =
        runTest {
            val feed =
                queuedStateTransferFeed(
                    AttachmentTransferStateFfi.FAILED,
                    AttachmentTransferStateFfi.QUEUED,
                    AttachmentTransferStateFfi.READY,
                )
            awaitNativeAttachment(feed) {
                demand(
                    AttachmentTransferStateFfi.FAILED,
                    AttachmentDemandIntent.Retry,
                    { error("Terminal request did not retry") },
                    { null },
                )
            }
            assertEquals(1, feed.closes)
        }

    private suspend fun demand(
        state: AttachmentTransferStateFfi,
        intent: AttachmentDemandIntent,
        onExplicit: suspend () -> AttachmentTransferStateFfi?,
        onRetry: suspend () -> AttachmentTransferStateFfi?,
    ): AttachmentTransferStateFfi? =
        requestInteractiveAttachmentDemand(
            state,
            demandIntent = intent,
            requestExplicit = onExplicit,
            retryTerminal = onRetry,
        )

    private companion object {
        val ACTIVE_STATES =
            listOf(
                AttachmentTransferStateFfi.NOT_REQUESTED,
                AttachmentTransferStateFfi.QUEUED,
                AttachmentTransferStateFfi.DOWNLOADING,
                AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
                AttachmentTransferStateFfi.DECRYPTING,
                AttachmentTransferStateFfi.VERIFYING_PLAINTEXT,
                AttachmentTransferStateFfi.RETRY_SCHEDULED,
                AttachmentTransferStateFfi.PAUSED,
                AttachmentTransferStateFfi.READY,
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                AttachmentTransferStateFfi.UNAVAILABLE,
            )
        val TERMINAL_STATES =
            listOf(
                AttachmentTransferStateFfi.FAILED,
                AttachmentTransferStateFfi.CANCELLED,
                AttachmentTransferStateFfi.REMOVED,
                AttachmentTransferStateFfi.CLEANED_BY_SETTING,
                AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
                AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
                AttachmentTransferStateFfi.RETRY_EXHAUSTED,
                AttachmentTransferStateFfi.STORAGE_BLOCKED,
            )
    }
}
