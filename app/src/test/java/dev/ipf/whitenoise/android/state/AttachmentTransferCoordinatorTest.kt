package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.ui.conversation.media.canRequestAttachmentOpen
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartAttachmentDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
