package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentMaterializationIntent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class NativeAttachmentTransfersTest {
    /** A policy hold needs a user action. A transient pause still has an outstanding download. */
    @Test
    fun pausedTransferWithPolicyReasonReturnsToRemote() {
        val paused = status(AttachmentTransferStateFfi.PAUSED)
        val held = paused.copy(policyBlockReason = dev.ipf.marmotkit.PolicyBlockReasonFfi.DISABLED)
        assertEquals(AttachmentTransferState.Downloading, paused.toPresentationState())
        assertEquals(AttachmentTransferState.Remote, held.toPresentationState())
    }

    /** Only an explicit request with complete native identity can demand transfer. */
    @Test
    fun `native demand is reserved for explicit requests with exact identity`() {
        val target = NativeAttachmentTarget("11".repeat(32), "22".repeat(32), 3)
        assertTrue(shouldUseNativeExplicitDemand(AttachmentDownloadPriority.Interactive, target))
        assertFalse(shouldUseNativeExplicitDemand(AttachmentDownloadPriority.Automatic, target))
        assertFalse(shouldUseNativeExplicitDemand(AttachmentDownloadPriority.Interactive, null))
    }

    /** Native terminal and active states map without losing cancellation semantics. */
    @Test
    fun `native transfer states preserve terminal and active meaning`() {
        assertEquals(AttachmentTransferState.Available, status(AttachmentTransferStateFfi.READY).toPresentationState())
        assertEquals(AttachmentTransferState.Failed, status(AttachmentTransferStateFfi.FAILED).toPresentationState())
        assertEquals(
            AttachmentTransferState.Cancelled,
            status(AttachmentTransferStateFfi.CANCELLED).toPresentationState(),
        )
        assertEquals(
            AttachmentTransferState.Downloading,
            status(AttachmentTransferStateFfi.VERIFYING_PLAINTEXT).toPresentationState(),
        )
        assertEquals(
            AttachmentTransferState.Remote,
            status(AttachmentTransferStateFfi.POLICY_BLOCKED).toPresentationState(),
        )
        assertEquals(
            AttachmentTransferState.StorageBlocked,
            status(AttachmentTransferStateFfi.STORAGE_BLOCKED).toPresentationState(),
        )
    }

    /** A storage-parked body ends observation (MDK readmits it) and presents as a storage problem, not Failed. */
    @Test
    fun `a storage-parked body ends observation and presents as storage`() {
        assertTrue(AttachmentTransferStateFfi.STORAGE_BLOCKED in NATIVE_TRANSFER_TERMINAL_FAILURES)
        assertEquals(
            AttachmentTransferState.StorageBlocked,
            NativeAttachmentTerminalException(AttachmentTransferStateFfi.STORAGE_BLOCKED).failedTransferState(),
        )
        assertEquals(
            AttachmentTransferState.Failed,
            NativeAttachmentTerminalException(AttachmentTransferStateFfi.FAILED).failedTransferState(),
        )
        assertEquals(AttachmentTransferState.Failed, IllegalStateException("x").failedTransferState())
        assertFalse(AttachmentTransferState.StorageBlocked.isTransferInProgress())
    }

    /** Retention cleanup is a terminal local absence, never an automatic retry or active download. */
    @Test
    fun `setting-cleaned media stays unavailable until a deliberate retry`() {
        val state = AttachmentTransferStateFfi.CLEANED_BY_SETTING
        assertEquals(AttachmentTransferState.NotRetained, status(state).toPresentationState())
        assertTrue(state in NATIVE_TRANSFER_TERMINAL_FAILURES)
        assertFalse(
            shouldRetryAttachmentDownloadWork(
                transientRetrySpent = false,
                failure = NativeAttachmentTerminalException(state),
            ),
        )
    }

    /**
     * Source checks: demands stay inside the first observation and its Cancel/Retry lane, and the explicit cancel
     * survives its caller.
     */
    @Test
    fun `acquisition demands inside its observation and explicit cancel is bounded`() {
        val acquisition = source().readText().functionBody("WhiteNoiseAppState.acquireNativeAttachment")
        val observationIndex = acquisition.indexOf("awaitNativeAttachment(")
        val laneIndex = acquisition.indexOf("attachmentUserActions.admit(")
        val demandIndex = acquisition.indexOf("requestNativeDemand(")
        assertTrue(observationIndex >= 0 && laneIndex > observationIndex && demandIndex > laneIndex)
        val bounded = cancellationSource().readText().substringBefore("/** Cancels the current native job")
        assertTrue("withContext(NonCancellable)" in bounded)
        assertTrue("withTimeoutOrNull(NATIVE_ATTACHMENT_CANCEL_TIMEOUT_MILLIS)" in bounded)
    }

    /** Cancellation after native subscribe returns still closes the newly owned feed. */
    @Test
    fun `cancelled subscription handoff closes native feed`() =
        runBlocking {
            val closed = AtomicBoolean()
            val owner =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val callerJob = currentCoroutineContext().job
                    awaitNativeAttachment(
                        open = {
                            callerJob.cancel()
                            object : NativeTransferFeed {
                                override suspend fun next() = yield().let { null }

                                override fun close() {
                                    closed.set(true)
                                }
                            }
                        },
                    ) { null }
                }
            owner.join()
            assertTrue(owner.isCancelled)
            assertTrue("cancellation stranded the native transfer subscription", closed.get())
        }

    /** Integrity/policy terminal states must never enter WorkManager's transient retry bucket. */
    @Test
    fun `native terminal failures are non retryable`() {
        val failure = NativeAttachmentTerminalException(AttachmentTransferStateFfi.FAILED)
        assertFalse(isTransientAttachmentDownloadFailure(failure))
        assertFalse(shouldRetryAttachmentDownloadWork(transientRetrySpent = false, failure = failure))
    }

    /** A canonical pre-admission snapshot proves cancellation needs no native command. */
    @Test
    fun cancellationBeforeAdmissionIsConfirmedWithoutACommand() =
        runBlocking {
            assertEquals(
                NativeAttachmentCancellationOutcome.NoWork,
                nativeAttachmentCancellationOutcome(status(AttachmentTransferStateFfi.NOT_REQUESTED)) {
                    error("No acquisition exists")
                },
            )
        }

    /** Missing identity or snapshot cannot establish that an actual native job has stopped. */
    @Test
    fun missingReferenceIsUnconfirmedExceptForCanonicalNoWork() =
        runBlocking {
            assertEquals(
                NativeAttachmentCancellationOutcome.Unconfirmed,
                nativeAttachmentCancellationOutcome(null) {
                    error("No identity exists")
                },
            )
            val phases = AttachmentTransferStateFfi.entries.filter { it != AttachmentTransferStateFfi.NOT_REQUESTED }
            for (phase in phases) {
                assertEquals(
                    NativeAttachmentCancellationOutcome.Unconfirmed,
                    nativeAttachmentCancellationOutcome(status(phase)) {
                        error("No reference exists")
                    },
                )
            }
        }

    /** The actual native command's Boolean remains authoritative when acquisition has a reference. */
    @Test
    fun nativeCancellationRejectionCannotClaimSuccess() =
        runBlocking {
            val current = status(AttachmentTransferStateFfi.DOWNLOADING).copy(reference = "native-body")
            assertEquals(
                NativeAttachmentCancellationOutcome.Acknowledged,
                nativeAttachmentCancellationOutcome(current) {
                    assertEquals("native-body", it)
                    true
                },
            )
            assertEquals(
                NativeAttachmentCancellationOutcome.Unconfirmed,
                nativeAttachmentCancellationOutcome(current) { false },
            )
        }

    /** Native `POLICY_BLOCKED` and host `UntrustedSender` deferrals stay calm `Remote`/`Idle`, never Failed. */
    @Test
    fun policyBlockedAndUntrustedDeferralNeverMarkTransferOrAutomaticMaterializationAsFailed() {
        val blocked = NativeAttachmentTerminalException(AttachmentTransferStateFfi.POLICY_BLOCKED)
        assertEquals(AttachmentTransferState.Remote, blocked.failedTransferState())

        val deferred =
            AttachmentAutomaticPolicyDeferredException(
                type = MediaAutoDownloadType.Image,
                hold = AutomaticAttachmentHold.UntrustedSender,
            )
        assertEquals(AttachmentTransferState.Remote, deferred.failedTransferState())

        var failed = false
        assertEquals(
            AttachmentMaterializationIntent.Idle,
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(blocked) { failed = true },
        )
        assertEquals(
            AttachmentMaterializationIntent.Idle,
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(deferred) { failed = true },
        )
        assertFalse(failed)

        val manualNext =
            AttachmentMaterializationIntent.Interactive.afterMaterializationFailure(blocked) { failed = true }
        assertEquals(AttachmentMaterializationIntent.Interactive, manualNext)
        assertTrue(failed)
    }

    private fun status(state: AttachmentTransferStateFfi) =
        AttachmentTransferStatusFfi(
            reference = null,
            state = state,
            policyBlockReason = null,
            attempt = 0u,
            received = 0u,
            total = null,
            retryAt = null,
        )

    /** Locates the production transfer owner in root- and module-scoped test layouts. */
    private fun source(): File = mainSourceFile("state/NativeAttachmentTransfers.kt")

    /** Locates the cancellation owner after acquisition and control responsibilities were separated. */
    private fun cancellationSource(): File = mainSourceFile("state/NativeAttachmentCancellation.kt")
}
