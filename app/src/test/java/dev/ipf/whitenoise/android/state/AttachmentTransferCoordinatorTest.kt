package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.ui.conversation.media.canRequestAttachmentOpen
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartAttachmentDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@Suppress("LargeClass") // Cohesive attachment transfer lifecycle, retry, and cancellation test matrix.
class AttachmentTransferCoordinatorTest {
    @Test
    fun availabilityPublishedAfterRegistrationBeforeSuspensionIsNotLost() =
        runBlocking {
            val signals = AttachmentAvailabilitySignals()
            val registeredSignal = signals.register("file")
            signals.onRefresh("file", available = false)
            signals.onRefresh("file", available = true)
            withTimeout(1_000) { registeredSignal.await() }
        }

    @Test
    fun availabilitySignalIsFreshAndAttachmentSpecific() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = true)
            coordinator.refresh("file") { true }
            val availability =
                async(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.awaitNextAvailability("file")
                }
            assertFalse(availability.isCompleted)
            coordinator.acquireState("other", initiallyAvailable = false)
            coordinator.refresh("other") { true }
            assertFalse(availability.isCompleted)
            coordinator.refresh("file") { true }
            assertFalse(availability.isCompleted)
            coordinator.refresh("file") { false }
            coordinator.refresh("file") { true }
            availability.await()
        }

    @Test
    fun autoDownloadAndTapShareOneTransferOwner() =
        withCoordinator { coordinator ->
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val load: suspend () -> ByteArray = {
                calls.incrementAndGet()
                release.await()
                byteArrayOf(1)
            }
            val automatic = coordinator.request("file", load) { true }
            val tapped = coordinator.request("file", load) { true }
            assertSame(automatic, tapped)
            assertEquals(1, calls.get())
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            release.complete(Unit)
            assertEquals(byteArrayOf(1).toList(), tapped.await().toList())
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun cacheRefreshCannotCancelOrDemoteAnActiveDownload() =
        withCoordinator { coordinator ->
            val release = CompletableDeferred<Unit>()
            val transfer =
                coordinator.request("file", load = {
                    release.await()
                    byteArrayOf(2)
                }) { true }
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            release.complete(Unit)
            transfer.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun staleCacheMissCannotDemoteACompletedDownload() =
        withCoordinator { coordinator ->
            val probeStarted = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val refresh =
                async {
                    coordinator.refresh("file") {
                        probeStarted.complete(Unit)
                        releaseProbe.await()
                        false
                    }
                }
            probeStarted.await()
            coordinator.request("file", load = { byteArrayOf(5) }) { true }.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
            releaseProbe.complete(Unit)
            refresh.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun definitiveColdL2HitCannotBeDemotedOrStartCompetingRemoteWork() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("cold-file", initiallyAvailable = false)
            val staleMissStarted = CompletableDeferred<Unit>()
            val releaseStaleMiss = CompletableDeferred<Unit>()
            val staleMiss =
                async {
                    coordinator.refresh("cold-file") {
                        staleMissStarted.complete(Unit)
                        releaseStaleMiss.await()
                        false
                    }
                }
            staleMissStarted.await()
            coordinator.refresh("cold-file") { true }
            val remoteCalls = AtomicInteger(0)
            if (
                shouldStartAttachmentDownload(
                    transferState = state.value,
                    policyAllowsDownload = true,
                    sourceEpoch = 1uL,
                    mine = false,
                )
            ) {
                remoteCalls.incrementAndGet()
            }
            releaseStaleMiss.complete(Unit)
            staleMiss.await()
            assertEquals(AttachmentTransferState.Available, state.value)
            assertEquals("the cache hit must suppress automatic remote work", 0, remoteCalls.get())
        }

    /** Rejects an old probe even when a reopened key reaches the same numeric tokens. */
    @Test
    fun retiredColdProbeCannotMutateAReopenedAttachmentState() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            val oldProbeStarted = CompletableDeferred<Unit>()
            val releaseOldProbe = CompletableDeferred<Unit>()
            val oldProbe =
                async {
                    coordinator.refresh("file") {
                        oldProbeStarted.complete(Unit)
                        releaseOldProbe.await()
                        false
                    }
                }
            oldProbeStarted.await()
            coordinator.releaseState("file")
            val reopened = coordinator.acquireState("file", initiallyAvailable = false)
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Available, reopened.value)
            releaseOldProbe.complete(Unit)
            oldProbe.await()
            assertEquals(AttachmentTransferState.Available, reopened.value)
        }

    @Test
    fun failedInitialCacheProbeFallsBackToRemoteWithoutDemotingAvailableState() =
        withCoordinator { coordinator ->
            coordinator.state("new", false)
            coordinator.refresh("new") { error("cache unavailable") }
            assertEquals(AttachmentTransferState.Remote, coordinator.state("new", false).value)
            coordinator.request("cached", load = { byteArrayOf(6) }) { true }.await()
            coordinator.refresh("cached") { error("cache unavailable") }
            assertEquals(AttachmentTransferState.Available, coordinator.state("cached", false).value)
        }

    @Test
    fun releasedObserverStateIsRetiredWhenNoTransferIsActive() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = AttachmentTransferCoordinator(scope)
            coordinator.acquireState("file", false)
            runBlocking { coordinator.refresh("file") { false } }
            assertEquals(AttachmentTransferState.Remote, coordinator.state("file", false).value)
            coordinator.releaseState("file")
            assertEquals(AttachmentTransferState.Resolving, coordinator.acquireState("file", false).value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun releasedObserverStateSurvivesUntilItsActiveTransferCompletes() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", false)
            val releaseTransfer = CompletableDeferred<Unit>()
            val transfer =
                coordinator.request("file", load = {
                    releaseTransfer.await()
                    byteArrayOf(7)
                }) { true }
            coordinator.releaseState("file")
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            releaseTransfer.complete(Unit)
            transfer.await()
            assertEquals(AttachmentTransferState.Resolving, coordinator.state("file", false).value)
        }

    @Test
    fun emptyMediaResultFailsTheMdkContract() =
        withCoordinator { coordinator ->
            val failure =
                runCatching {
                    coordinator.request("file", load = { byteArrayOf() }) { false }.await()
                }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(AttachmentTransferState.Failed, coordinator.state("file", false).value)
        }

    /** A confirmed cache loss settles without automatic work; uncertain probes preserve it and a tap can retry. */
    @Test
    fun previouslyAvailableBodyMissingFromCacheRequiresExplicitRetry() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = true)
            coordinator.refresh("file") { error("temporarily unreadable") }
            assertEquals(AttachmentTransferState.Available, state.value)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.NotRetained, state.value)
            assertFalse(shouldStartAttachmentDownload(state.value, true, 1uL, mine = false))
            assertTrue(canRequestAttachmentOpen(state.value, 1uL, mine = false))
            coordinator.refresh("file") { false }
            coordinator.refresh("file") { error("temporarily unreadable") }
            assertEquals(AttachmentTransferState.NotRetained, state.value)
            coordinator.request("file", load = { byteArrayOf(3) }) { true }.await()
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    @Test
    fun completedButUnretainedDownloadDoesNotPresentAsCached() =
        withCoordinator { coordinator ->
            coordinator.request("file", load = { byteArrayOf(3) }) { false }.await()
            assertEquals(AttachmentTransferState.NotRetained, coordinator.state("file", false).value)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.NotRetained, coordinator.state("file", false).value)
        }

    @Test
    fun cancelWithoutALiveOwnerPublishesCancelledFromEveryInProgressState() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = AttachmentTransferCoordinator(scope)
            coordinator.acquireState("resolving", initiallyAvailable = false)
            coordinator.cancel("resolving")(true)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("resolving", false).value)
            coordinator.acquireState("remote", initiallyAvailable = false)
            runBlocking { coordinator.refresh("remote") { false } }
            assertEquals(AttachmentTransferState.Remote, coordinator.state("remote", false).value)
            coordinator.cancel("remote")(true)
            assertEquals(
                "a key that is not transferring has nothing to cancel",
                AttachmentTransferState.Remote,
                coordinator.state("remote", false).value,
            )
            coordinator.cancel("never-seen")(true)
            assertEquals(AttachmentTransferState.Resolving, coordinator.acquireState("never-seen", false).value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelDuringTransferCancelsJoinersAndPublishesCancelled() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            val neverCompletes = CompletableDeferred<Unit>()
            val transfer =
                coordinator.request("file", load = {
                    neverCompletes.await()
                    byteArrayOf(1)
                }) { true }
            val joiner = coordinator.request("file", load = { error("never used") }) { true }
            assertSame(transfer, joiner)
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            coordinator.cancel("file")(true)
            val failure = runCatching { transfer.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            // A cancelled owner must not stay registered, so one tap
            // starts exactly one fresh transfer.
            val restarted = coordinator.request("file", load = { byteArrayOf(2) }) { true }
            assertNotSame(transfer, restarted)
            assertEquals(byteArrayOf(2).toList(), restarted.await().toList())
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    /** Host detachment does not imply cancellation; native failure remains explicit. */
    @Test
    fun cancellationWaitsForNativeAcknowledgement() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", false)
            val transfer =
                coordinator.request("file", {
                    CompletableDeferred<Unit>().await()
                    byteArrayOf(1)
                }) { true }
            val acknowledge = coordinator.cancel("file")
            assertTrue(runCatching { transfer.await() }.exceptionOrNull() is CancellationException)
            assertEquals(AttachmentTransferState.Downloading, state.value)
            acknowledge(false)
            assertEquals(AttachmentTransferState.Failed, state.value)
            acknowledge(true)
            assertEquals(AttachmentTransferState.Cancelled, state.value)
        }

    /** An old native cancellation callback cannot cancel a later deliberate retry. */
    @Test
    fun lateCancellationAcknowledgementCannotOverwriteRetry() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", false)
            val acknowledge = coordinator.cancel("file")
            val release = CompletableDeferred<Unit>()
            val retry =
                coordinator.request("file", {
                    release.await()
                    byteArrayOf(2)
                }) { true }
            acknowledge(true)
            assertEquals(AttachmentTransferState.Downloading, state.value)
            release.complete(Unit)
            retry.await()
            assertEquals(AttachmentTransferState.Available, state.value)
            acknowledge(false)
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    @Test
    fun cancelAfterCompletionLeavesTheCompletedTerminalStateAlone() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            coordinator.request("file", load = { byteArrayOf(9) }) { true }.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
            coordinator.cancel("file")(true)
            assertEquals(
                "a completion that published first wins the cancel race",
                AttachmentTransferState.Available,
                coordinator.state("file", false).value,
            )
        }

    @Test
    fun staleRefreshCannotOverwriteCancelledButAVerifiedCachePublicationStillCan() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            val probeStarted = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            val staleRefresh =
                async {
                    coordinator.refresh("file") {
                        probeStarted.complete(Unit)
                        releaseProbe.await()
                        false
                    }
                }
            probeStarted.await()
            coordinator.cancel("file")(true)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            releaseProbe.complete(Unit)
            staleRefresh.await()
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            // A fresh miss keeps Cancelled, while a verified cache
            // publication that won the race is still the truthful state.
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun scopeTeardownStillRestoresTheStateBeforeTheDownload() =
        runBlocking {
            withTimeout(5_000) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val coordinator = AttachmentTransferCoordinator(scope)
                val state = coordinator.acquireState("file", initiallyAvailable = false)
                val transfer =
                    coordinator.request("file", load = {
                        CompletableDeferred<Unit>().await()
                        byteArrayOf(1)
                    }) { true }
                transfer.cancel()
                assertEquals(AttachmentTransferState.Remote, state.value)
                scope.cancel()
            }
        }

    @Test
    fun cancelledAttachmentsDoNotAutomaticallyRestart() {
        assertFalse(
            shouldStartAttachmentDownload(
                transferState = AttachmentTransferState.Cancelled,
                policyAllowsDownload = true,
                sourceEpoch = 1uL,
                mine = false,
            ),
        )
        assertTrue(
            "a tap must still be able to download a cancelled attachment again",
            canRequestAttachmentOpen(AttachmentTransferState.Cancelled, sourceEpoch = 1uL, mine = false),
        )
    }

    @Test
    fun failedDownloadCanBeRetriedManually() =
        withCoordinator { coordinator ->
            runCatching {
                coordinator.request("file", load = { error("permanent") }) { false }.await()
            }
            assertEquals(AttachmentTransferState.Failed, coordinator.state("file", false).value)
            val bytes = coordinator.request("file", load = { byteArrayOf(4) }) { true }.await()
            assertEquals(byteArrayOf(4).toList(), bytes.toList())
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    /** A tap that joins an automatic policy refusal during its availability probe publishes Failed, not the block. */
    @Test
    fun tapDuringPolicyRefusalProbeDoesNotRetainTheAutomaticBlock() =
        withCoordinator { coordinator ->
            val probing = CompletableDeferred<Unit>()
            val probeResult = CompletableDeferred<Boolean>()
            val refusal =
                NativeAttachmentTerminalException(
                    AttachmentTransferStateFfi.POLICY_BLOCKED,
                    policyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                )
            val transfer =
                coordinator.request("file", automatic = true, referenceKey = "ref", load = { throw refusal }) {
                    probing.complete(Unit)
                    probeResult.await()
                }
            probing.await()
            assertTrue("the refused load is still running its probe", coordinator.markTapped("file"))
            probeResult.complete(false)
            runCatching { transfer.await() }
            assertEquals(AttachmentTransferState.Failed, coordinator.state("file", false).value)
            assertNull(coordinator.retainedPolicyBlock("file").value)
        }

    /** A retry made while the cancelled transfer unwinds starts its own transfer and is left alone by the old one. */
    @Test
    fun retryWhileCancelledTransferUnwindsStartsAFreshTransfer() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            unwinding.assertStillUnwinding()

            val releaseRetry = CompletableDeferred<Unit>()
            val retry =
                coordinator.request("file", load = {
                    releaseRetry.await()
                    byteArrayOf(2)
                }) { true }
            assertNotSame(unwinding.transfer, retry)
            assertEquals(AttachmentCancellationState.None, coordinator.cancellationState("file").value)

            unwinding.finish()
            acknowledge(true)
            assertTrue("the old completion must not evict the retry", coordinator.markTapped("file"))
            releaseRetry.complete(Unit)
            assertEquals(byteArrayOf(2).toList(), retry.await().toList())
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    /** A tap neither joins nor promotes a transfer the user has cancelled. */
    @Test
    fun tapWhileCancelledTransferUnwindsDoesNotPromoteIt() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            assertTrue(coordinator.markTapped("file"))
            coordinator.cancel("file")
            unwinding.assertStillUnwinding()

            assertFalse(coordinator.isTapped("file"))
            assertFalse(coordinator.interactiveActive("file").value)
            assertFalse(coordinator.markTapped("file"))
            assertFalse(coordinator.interactiveActive("file").value)
            unwinding.finish()
        }

    /** A retry refused at admission is shown at once and ends the Cancel it superseded. */
    @Test
    fun retryFailureIsPublishedWhileCancelledTransferUnwinds() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            coordinator.cancel("file")
            unwinding.assertStillUnwinding()

            coordinator.recordExplicitRetryFailure("file", AttachmentTransferState.Failed)
            assertEquals(AttachmentTransferState.Failed, state.value)
            assertEquals(AttachmentCancellationState.None, coordinator.cancellationState("file").value)
            unwinding.finish()
            assertEquals(AttachmentTransferState.Failed, state.value)
        }

    /** A miss cannot end a pending Cancel, while a verified body does and outlasts the acknowledgement. */
    @Test
    fun verifiedRefreshWinsWhileCancelledTransferUnwinds() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            unwinding.assertStillUnwinding()

            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.Downloading, state.value)
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Available, state.value)
            assertEquals(AttachmentCancellationState.None, coordinator.cancellationState("file").value)
            unwinding.finish()
            acknowledge(false)
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    /** A transfer cancelled from outside is not joinable either, and cannot undo a refresh made as it unwinds. */
    @Test
    fun externallyCancelledTransferUnwindingDoesNotOwnTheSlot() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            unwinding.transfer.cancel()
            unwinding.assertStillUnwinding()

            assertFalse(coordinator.markTapped("file"))
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Available, state.value)
            unwinding.finish()
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    /** An externally cancelled transfer is replaced by the next request. */
    @Test
    fun requestReplacesAnExternallyCancelledTransferStillUnwinding() =
        withCoordinator { coordinator ->
            val unwinding = unwindingTransfer(coordinator)
            unwinding.transfer.cancel()
            unwinding.assertStillUnwinding()

            val retry = coordinator.request("file", load = { byteArrayOf(2) }) { true }
            assertNotSame(unwinding.transfer, retry)
            assertEquals(byteArrayOf(2).toList(), retry.await().toList())
            unwinding.finish()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    /** Leaving the screen keeps the state until native answers the Cancel, then retires it. */
    @Test
    fun releasedStateIsKeptUntilThePendingCancelIsAcknowledged() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            coordinator.releaseState("file")
            unwinding.finish()
            assertSame(AttachmentCancellationState.Pending, coordinator.cancellationState("file").value)

            acknowledge(true)
            assertEquals(AttachmentTransferState.Cancelled, state.value)
            assertEquals(AttachmentTransferState.Resolving, coordinator.acquireState("file", false).value)
        }

    /** A retry refusal arriving after the body was verified cannot take the local copy away. */
    @Test
    fun lateRetryRefusalKeepsAVerifiedBodyAvailable() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            coordinator.cancel("file")
            coordinator.refresh("file") { true }
            unwinding.assertStillUnwinding()

            coordinator.recordExplicitRetryFailure("file", AttachmentTransferState.Failed)
            assertEquals(AttachmentTransferState.Available, state.value)
            unwinding.finish()
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    /** A cache hit still in flight when native acknowledges a Cancel is kept, while a held miss stays rejected. */
    @Test
    fun cancelAcknowledgementDoesNotDiscardAnInFlightCacheHit() =
        withCoordinator { coordinator ->
            listOf(
                true to AttachmentTransferState.Available,
                false to AttachmentTransferState.Cancelled,
            ).forEach { (cached, expected) ->
                val key = "file-$cached"
                val state = coordinator.acquireState(key, initiallyAvailable = false)
                val transfer =
                    coordinator.request(key, load = {
                        CompletableDeferred<Unit>().await()
                        byteArrayOf(1)
                    }) { true }
                val acknowledge = coordinator.cancel(key)
                assertTrue(transfer.isCancelled)
                val probe = CompletableDeferred<Boolean>()
                val refresh = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refresh(key) { probe.await() } }

                acknowledge(true)
                probe.complete(cached)
                refresh.await()
                assertEquals(expected, state.value)
                assertEquals(AttachmentCancellationState.None, coordinator.cancellationState(key).value)
            }
        }

    /** Leaving and returning after an unconfirmed Cancel retires it even while the cancelled transfer unwinds. */
    @Test
    fun settledCancelFailureRetiresWhenTheCardLeaves() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            acknowledge(false)
            coordinator.releaseState("file")

            val state = coordinator.acquireState("file", initiallyAvailable = false)
            assertEquals(AttachmentCancellationState.None, coordinator.cancellationState("file").value)
            assertEquals(AttachmentTransferState.Resolving, state.value)
            unwinding.finish()
        }

    /** Refusing Retry after an unconfirmed Cancel keeps Unconfirmed so stale native progress cannot hide Retry. */
    @Test
    fun refusedRetryAfterUnconfirmedCancelKeepsUnconfirmedOverStaleNativeProgress() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            acknowledge(false)
            coordinator.recordExplicitRetryFailure("file", AttachmentTransferState.Failed)

            assertEquals(AttachmentCancellationState.Unconfirmed, coordinator.cancellationState("file").value)
            val staleNative =
                NativeAttachmentProgress(
                    phase = dev.ipf.marmotkit.AttachmentTransferStateFfi.DOWNLOADING,
                    attempt = 1u,
                    received = 10u,
                    total = 100u,
                    retryAt = null,
                    reference = null,
                )
            assertEquals(
                AttachmentTransferState.Failed,
                attachmentFilePresentationState(state.value, staleNative, coordinator.cancellationState("file").value),
            )
            unwinding.finish()
        }

    /** A verified cache hit started before a refused Retry still promotes to Available after unwind. */
    @Test
    fun verifiedCacheHitSurvivesExplicitRetryRefusalWhileUnwinding() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            acknowledge(true)

            val probe = CompletableDeferred<Boolean>()
            val refresh = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refresh("file") { probe.await() } }
            coordinator.recordExplicitRetryFailure("file", AttachmentTransferState.Failed)
            unwinding.finish()

            probe.complete(true)
            refresh.await()
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    /** A verified cache hit started before Cancel still promotes to Available while a miss stays fenced. */
    @Test
    fun cacheHitStartedBeforeCancelPromotesToAvailableWhileUnwinding() =
        withCoordinator { coordinator ->
            listOf(
                true to AttachmentTransferState.Available,
                false to AttachmentTransferState.Downloading,
            ).forEach { (cached, expected) ->
                val key = "pre-cancel-$cached"
                val state = coordinator.acquireState(key, initiallyAvailable = false)
                val probe = CompletableDeferred<Boolean>()
                val refresh = async(start = CoroutineStart.UNDISPATCHED) { coordinator.refresh(key) { probe.await() } }
                val acknowledge = coordinator.cancel(key, nativeActive = true)

                probe.complete(cached)
                refresh.await()
                assertEquals(expected, state.value)
                if (cached) {
                    assertEquals(AttachmentCancellationState.None, coordinator.cancellationState(key).value)
                    acknowledge(true)
                    assertEquals(AttachmentTransferState.Available, state.value)
                } else {
                    assertEquals(AttachmentCancellationState.Pending, coordinator.cancellationState(key).value)
                }
            }
        }

    /** An accepted or rejected in-place retry clears an active Cancel claim while the card stays mounted. */
    @Test
    fun clearPendingCancellationClearsUnconfirmedClaimForInPlaceRetry() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", initiallyAvailable = false)
            val unwinding = unwindingTransfer(coordinator)
            val acknowledge = coordinator.cancel("file")
            acknowledge(false)
            unwinding.finish()
            assertEquals(AttachmentCancellationState.Unconfirmed, coordinator.cancellationState("file").value)

            coordinator.clearPendingCancellation("file")
            assertEquals(AttachmentCancellationState.None, coordinator.cancellationState("file").value)
            acknowledge(true)
            assertEquals(AttachmentTransferState.Failed, state.value)
        }

    /** A transfer whose load keeps running after cancellation until [finish] is called. */
    private class UnwindingTransfer(
        val transfer: Deferred<ByteArray>,
        private val release: CompletableDeferred<Unit>,
    ) {
        /** Proves the test is inside the window between cancellation and completion. */
        fun assertStillUnwinding() {
            assertTrue(transfer.isCancelled)
            assertFalse(transfer.isCompleted)
        }

        /** Lets the cancelled load return. */
        suspend fun finish() {
            release.complete(Unit)
            transfer.join()
        }
    }

    /** Starts a transfer for "file" that cannot complete as soon as it is cancelled. */
    private fun unwindingTransfer(coordinator: AttachmentTransferCoordinator): UnwindingTransfer {
        val release = CompletableDeferred<Unit>()
        val transfer =
            coordinator.request("file", load = {
                withContext(NonCancellable) { release.await() }
                byteArrayOf(1)
            }) { true }
        return UnwindingTransfer(transfer, release)
    }

    /** Runs [block] against a coordinator whose unconfined supervisor scope is cancelled afterwards. */
    private fun withCoordinator(block: suspend CoroutineScope.(AttachmentTransferCoordinator) -> Unit) =
        runBlocking {
            withTimeout(5_000) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                try {
                    block(AttachmentTransferCoordinator(scope))
                } finally {
                    scope.cancel()
                }
            }
        }
}
