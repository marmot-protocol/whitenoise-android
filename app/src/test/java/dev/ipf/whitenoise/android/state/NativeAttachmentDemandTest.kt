package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeAttachmentDemandTest {
    /** Both local removal states require readmission, and a superseded tap stops before the second fetch. */
    @Test
    fun removedLibraryDownloadRetriesOnlyAfterReadmission() =
        runTest {
            for (state in listOf(AttachmentTransferStateFfi.REMOVED, AttachmentTransferStateFfi.CLEANED_BY_SETTING)) {
                for (admitted in listOf(true, false)) {
                    var attempts = 0
                    var admissions = 0
                    retryRemovedLibraryDownload(
                        fetch = {
                            attempts += 1
                            if (attempts == 1) throw NativeAttachmentTerminalException(state)
                            assertEquals(1, admissions)
                        },
                        readmit = {
                            admissions += 1
                            admitted
                        },
                    )
                    assertEquals(1, admissions)
                    assertEquals(if (admitted) 2 else 1, attempts)
                }
            }
        }

    /** Ordinary first downloads and other terminal failures do not reset native demand. */
    @Test
    fun ordinaryLibraryDownloadKeepsItsResult() =
        runTest {
            retryRemovedLibraryDownload(fetch = {}, readmit = { error("Unexpected readmission") })
            val failure = NativeAttachmentTerminalException(AttachmentTransferStateFfi.STORAGE_BLOCKED)
            val result =
                runCatchingCancellable {
                    retryRemovedLibraryDownload(
                        fetch = { throw failure },
                        readmit = { error("Unexpected readmission") },
                    )
                }
            assertEquals(failure, result.exceptionOrNull())
        }

    /** Ordinary taps join scheduled work or override automatic policy without requesting a restart. */
    @Test
    fun activeTransfersNeverChooseRestart() =
        runTest {
            for (state in listOf(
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
            )) {
                var requests = 0
                repeat(3) {
                    assertEquals(
                        state,
                        requestInteractiveAttachmentDemand(
                            state,
                            demandIntent = AttachmentDemandIntent.Join,
                            requestExplicit = {
                                requests += 1
                                state
                            },
                            retryTerminal = { error("An ordinary tap restarted $state") },
                        ),
                    )
                }
                assertEquals(3, requests)
            }
        }

    /** A deliberate request keeps recovery for terminal work; a parked body is readmitted only by download-again. */
    @Test
    fun terminalTransfersKeepDeliberateRetry() =
        runTest {
            for (state in listOf(
                AttachmentTransferStateFfi.FAILED,
                AttachmentTransferStateFfi.CANCELLED,
                AttachmentTransferStateFfi.REMOVED,
                AttachmentTransferStateFfi.CLEANED_BY_SETTING,
                AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
                AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
                AttachmentTransferStateFfi.RETRY_EXHAUSTED,
                AttachmentTransferStateFfi.STORAGE_BLOCKED,
            )) {
                var retries = 0
                assertEquals(
                    null,
                    requestInteractiveAttachmentDemand(
                        state,
                        demandIntent = AttachmentDemandIntent.Retry,
                        requestExplicit = { error("A terminal retry only joined $state") },
                        retryTerminal = {
                            retries += 1
                            null
                        },
                    ),
                )
                assertEquals(1, retries)
            }
        }

    /** Ordinary Open or Save never grants terminal recovery, even after durable job replacement. */
    @Test
    fun ordinaryJoinsDoNotRestartTerminalTransfers() =
        runTest {
            for (state in listOf(
                AttachmentTransferStateFfi.FAILED,
                AttachmentTransferStateFfi.CANCELLED,
                AttachmentTransferStateFfi.REMOVED,
                AttachmentTransferStateFfi.CLEANED_BY_SETTING,
                AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
                AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
                AttachmentTransferStateFfi.RETRY_EXHAUSTED,
                AttachmentTransferStateFfi.STORAGE_BLOCKED,
            )) {
                repeat(10) {
                    assertEquals(
                        state,
                        requestInteractiveAttachmentDemand(
                            state,
                            AttachmentDemandIntent.Join,
                            requestExplicit = { error("Terminal join issued new demand for $state") },
                            retryTerminal = { error("Terminal join reset retry budgets for $state") },
                        ),
                    )
                }
            }
        }

    /** Replayed durable work observes an existing native acquisition without issuing fresh demand. */
    @Test
    fun durableRetriesDoNotRearmExistingWork() =
        runTest {
            val existingStates =
                AttachmentTransferStateFfi.entries.filter { it != AttachmentTransferStateFfi.NOT_REQUESTED }
            for (state in existingStates) {
                assertEquals(
                    state,
                    requestInteractiveAttachmentDemand(
                        state,
                        demandIntent = AttachmentDemandIntent.Observe,
                        requestExplicit = { error("Durable retry issued explicit demand for $state") },
                        retryTerminal = { error("Durable retry restarted $state") },
                    ),
                )
            }
            assertEquals(
                AttachmentTransferStateFfi.QUEUED,
                requestInteractiveAttachmentDemand(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    demandIntent = AttachmentDemandIntent.Observe,
                    requestExplicit = { AttachmentTransferStateFfi.QUEUED },
                    retryTerminal = { error("First demand used restart") },
                ),
            )
        }

    /** An idempotent request already ready after admission cannot wait for an unnecessary update. */
    @Test
    fun readyRequestClosesObservationImmediately() =
        runTest {
            val feed = Feed(listOf(AttachmentTransferStateFfi.NOT_REQUESTED))
            awaitNativeAttachment(feed) {
                requestInteractiveAttachmentDemand(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    demandIntent = AttachmentDemandIntent.Join,
                    requestExplicit = { AttachmentTransferStateFfi.READY },
                    retryTerminal = { error("Ready request was restarted") },
                )
            }
            assertEquals(1, feed.closes)
        }

    /** A deliberate terminal retry consumes fresh progress without treating the initial failure as final. */
    @Test
    fun terminalRetryObservesFreshAcquisition() =
        runTest {
            val feed =
                Feed(
                    listOf(
                        AttachmentTransferStateFfi.FAILED,
                        AttachmentTransferStateFfi.QUEUED,
                        AttachmentTransferStateFfi.READY,
                    ),
                )
            awaitNativeAttachment(feed) {
                requestInteractiveAttachmentDemand(
                    AttachmentTransferStateFfi.FAILED,
                    demandIntent = AttachmentDemandIntent.Retry,
                    requestExplicit = { error("Terminal request did not retry") },
                    retryTerminal = { null },
                )
            }
            assertEquals(1, feed.closes)
        }

    /**
     * Background `Observe` leaves persisted `POLICY_BLOCKED(SIZE_LIMIT)` untouched, both explicit `Join` and `Retry`
     * clear `size_blocked_max` via `downloadAttachmentAgain`, and `POLICY_BLOCKED(UNTRUSTED_HOST)` promotes explicitly.
     */
    @Test
    fun persistedSizeLimitClearsOnExplicitJoinOrRetryWhileObserveLeavesItBlocked() =
        runTest {
            assertEquals(
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                requestInteractiveAttachmentDemand(
                    current = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    demandIntent = AttachmentDemandIntent.Observe,
                    requestExplicit = { error("Observe must not call requestExplicit on SIZE_LIMIT") },
                    retryTerminal = { error("Observe must not call downloadAttachmentAgain") },
                    currentPolicyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                ),
            )
            assertEquals(
                AttachmentTransferStateFfi.QUEUED,
                requestInteractiveAttachmentDemand(
                    current = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    demandIntent = AttachmentDemandIntent.Join,
                    requestExplicit = { error("Join must clear persisted SIZE_LIMIT via downloadAttachmentAgain") },
                    retryTerminal = { AttachmentTransferStateFfi.QUEUED },
                    currentPolicyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                ),
            )
            assertEquals(
                AttachmentTransferStateFfi.QUEUED,
                requestInteractiveAttachmentDemand(
                    current = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    demandIntent = AttachmentDemandIntent.Retry,
                    requestExplicit = { error("Retry must clear SIZE_LIMIT through downloadAttachmentAgain") },
                    retryTerminal = { AttachmentTransferStateFfi.QUEUED },
                    currentPolicyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                ),
            )
            assertEquals(
                AttachmentTransferStateFfi.QUEUED,
                requestInteractiveAttachmentDemand(
                    current = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    demandIntent = AttachmentDemandIntent.Join,
                    requestExplicit = { AttachmentTransferStateFfi.QUEUED },
                    retryTerminal = { error("UNTRUSTED_HOST must use explicit promotion, not retry") },
                    currentPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                ),
            )
        }

    /** Explicit hard-ceiling refusals must not retry a second time, while automatic policy refusals recover on tap. */
    @Test
    fun acquireOrRecoverByTapRecoversAutomaticPolicyBlockButNotExplicitHardCeiling() =
        runTest {
            var explicitCalls = 0
            try {
                acquireOrRecoverByTap(tapped = { true }) {
                    explicitCalls += 1
                    throw NativeAttachmentTerminalException(
                        state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                        demandRevision = NativeDemandRevision(appliedRevision = 1L, automaticDemand = false),
                        policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                    )
                }
                error("Explicit hard-ceiling refusal must rethrow without retrying")
            } catch (expected: NativeAttachmentTerminalException) {
                assertEquals(PolicyBlockReasonFfi.SIZE_LIMIT, expected.policyBlockReason)
            }
            assertEquals(1, explicitCalls)

            var automaticCalls = 0
            val recovered =
                acquireOrRecoverByTap(tapped = { true }) { recovering ->
                    automaticCalls += 1
                    if (!recovering) {
                        throw NativeAttachmentTerminalException(
                            state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                            demandRevision = NativeDemandRevision(appliedRevision = 1L, automaticDemand = true),
                            policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                        )
                    }
                    "recovered"
                }
            assertEquals("recovered", recovered)
            assertEquals(2, automaticCalls)
        }

    /** Extra reads fail so tests detect waits after a ready admission or completed transfer. */
    private class Feed(
        states: List<AttachmentTransferStateFfi>,
    ) : NativeTransferFeed {
        private val states = ArrayDeque(states)
        var closes = 0

        /** Emits one complete status using the same vocabulary as the native subscription. */
        override suspend fun next() =
            AttachmentTransferSnapshotFfi(
                listOf(AttachmentTransferStatusFfi(null, states.removeFirst(), null, 0u, 0u, null, null)),
            )

        /** Counts lexical disposal without cancelling durable native work. */
        override fun close() {
            closes += 1
        }
    }
}
