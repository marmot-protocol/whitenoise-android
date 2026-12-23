package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.AutomaticAttachmentRequestFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentMaterializationIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** Automatic demand preserves MDK's typed policy-block reason and terminal exceptions unwrap it. */
    @Test
    fun automaticDemandPreservesPolicyBlockReason() =
        runTest {
            val target = AttachmentLocalTargetFfi("msg-1", "src-1", 0u)
            val engine =
                nativeBoundary { method, _ ->
                    check(method == "requestAutomaticAttachment")
                    AutomaticAttachmentRequestFfi(
                        status(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST),
                        newlyQueued = false,
                    )
                }
            val request = AttachmentTransferRequest("account", "group", "msg-1", 0, "src-1")
            val outcome = engine.requestNativeDemand(request, target, automatic = true, AttachmentDemandIntent.Join)
            assertEquals(
                NativeTransferOutcome(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST),
                outcome,
            )
            val blocked =
                NativeAttachmentTerminalException(
                    state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                )
            assertEquals(PolicyBlockReasonFfi.SIZE_LIMIT, blocked.nativePolicyBlockReason())
            assertEquals(
                PolicyBlockReasonFfi.SIZE_LIMIT,
                IllegalStateException("wrapped", blocked).nativePolicyBlockReason(),
            )
            assertNull(
                NativeAttachmentTerminalException(
                    state = AttachmentTransferStateFfi.FAILED,
                    policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                ).nativePolicyBlockReason(),
            )
        }

    /**
     * Coordinator slots retain reference-scoped policy blocks on automatic refusal, clear them immediately while a
     * replacement request is still suspended, fail explicit policy blocks, and let local availability win late races.
     */
    @Test
    fun coordinatorRetainsClearsAndFencesPolicyBlockReasons() =
        runTest {
            val blocked =
                NativeAttachmentTerminalException(
                    state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                )
            val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val coordinator = AttachmentTransferCoordinator(coordinatorScope)
                val key = "msg-1#0"
                coordinator.acquireState(key, initiallyAvailable = false)
                val retainedFlow = coordinator.retainedPolicyBlock(key)
                val interactiveFlow = coordinator.interactiveActive(key)
                val stateFlow = coordinator.state(key, initiallyAvailable = false)
                val autoRefusal =
                    coordinator.request(
                        key = key,
                        automatic = true,
                        referenceKey = "1:hash-a",
                        load = { throw blocked },
                        availableAfterLoad = { false },
                    )
                assertTrue(runCatching { autoRefusal.await() }.isFailure)
                assertEquals(AttachmentTransferState.Remote, stateFlow.value)
                assertEquals(RetainedPolicyBlock("1:hash-a", PolicyBlockReasonFfi.SIZE_LIMIT), retainedFlow.value)

                val holdRetry = CompletableDeferred<ByteArray>()
                val retry =
                    coordinator.request(
                        key = key,
                        automatic = false,
                        referenceKey = "1:hash-a",
                        load = { holdRetry.await() },
                        availableAfterLoad = { true },
                    )
                assertNull(
                    "a pending replacement request must clear the prior block before finishing",
                    retainedFlow.value,
                )
                assertTrue("interactive request must mark slot active while in flight", interactiveFlow.value)
                holdRetry.complete(byteArrayOf(1, 2, 3))
                retry.await()
                assertEquals(AttachmentTransferState.Available, stateFlow.value)
                assertFalse(interactiveFlow.value)
                assertNull(retainedFlow.value)
                coordinator.releaseState(key)
            } finally {
                coordinatorScope.cancel()
            }
        }

    /** Explicit `POLICY_BLOCKED` fails the slot, and a late automatic refusal yields to local availability. */
    @Test
    fun coordinatorFailsExplicitSizeBlockAndPrefersAvailabilityOverLateAutomaticRefusal() =
        runTest {
            val sizeBlocked =
                NativeAttachmentTerminalException(
                    state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                    policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                )
            val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val coordinator = AttachmentTransferCoordinator(coordinatorScope)
                val key = "msg-2#0"
                coordinator.acquireState(key, initiallyAvailable = false)
                val retainedFlow = coordinator.retainedPolicyBlock(key)
                val stateFlow = coordinator.state(key, initiallyAvailable = false)

                val explicitFailure =
                    coordinator.request(
                        key = key,
                        automatic = false,
                        referenceKey = "1:hash-explicit",
                        load = { throw sizeBlocked },
                        availableAfterLoad = { false },
                    )
                assertTrue(runCatching { explicitFailure.await() }.isFailure)
                assertEquals(AttachmentTransferState.Failed, stateFlow.value)
                assertNull("explicit SIZE_LIMIT failure must not look like calm Tap to download", retainedFlow.value)

                val lateAutomaticRefusal =
                    coordinator.request(
                        key = key,
                        automatic = true,
                        referenceKey = "1:hash-ready",
                        load = { throw sizeBlocked },
                        availableAfterLoad = { true },
                    )
                assertTrue(runCatching { lateAutomaticRefusal.await() }.isFailure)
                assertEquals(AttachmentTransferState.Available, stateFlow.value)
                assertNull("local availability must beat a late automatic refusal", retainedFlow.value)
                coordinator.releaseState(key)
            } finally {
                coordinatorScope.cancel()
            }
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

    /** Builds one native status with an optional typed policy-block reason. */
    private fun status(
        state: AttachmentTransferStateFfi,
        policyBlockReason: PolicyBlockReasonFfi? = null,
    ) = AttachmentTransferStatusFfi(
        reference = null,
        state = state,
        policyBlockReason = policyBlockReason,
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
