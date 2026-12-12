package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.media.canRequestAttachmentOpen
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartAttachmentDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AttachmentTransferCoordinatorTest {
    @Test
    fun availabilityPublishedAfterRegistrationBeforeSuspensionIsNotLost() =
        runBlocking {
            val signals = AttachmentAvailabilitySignals()
            val registered = signals.register("file")
            signals.onRefresh("file", available = false)
            signals.onRefresh("file", available = true)
            withTimeout(1_000) { registered.await() }
        }

    @Test
    fun availabilitySignalIsFreshAndAttachmentSpecific() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", initiallyAvailable = true)
            coordinator.refresh("file") { true }
            val availability = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitNextAvailability("file") }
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
            val transfer = coordinator.startHeldLoad(byte = 2, release = release)
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            release.complete(Unit)
            transfer.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun staleCacheMissCannotDemoteACompletedDownload() =
        withCoordinator { coordinator ->
            val (refresh, releaseProbe) = startHeldMissRefresh(coordinator)
            coordinator.completeLoad(byte = 5)
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
            releaseProbe.complete(Unit)
            refresh.await()
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun definitiveColdL2HitCannotBeDemotedOrStartCompetingRemoteWork() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("cold-file", false)
            val (staleMiss, releaseStaleMiss) = startHeldMissRefresh(coordinator, "cold-file")
            coordinator.refresh("cold-file") { true }
            val remoteCalls = AtomicInteger(0)
            if (shouldStartAttachmentDownload(state.value, policyAllowsDownload = true, 1uL, mine = false)) {
                remoteCalls.incrementAndGet()
            }
            releaseStaleMiss.complete(Unit)
            staleMiss.await()
            assertEquals(AttachmentTransferState.Available, state.value)
            assertEquals("the cache hit must suppress automatic remote work", 0, remoteCalls.get())
        }

    @Test
    fun retiredColdProbeCannotMutateAReopenedAttachmentState() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", false)
            val (oldProbe, releaseOldProbe) = startHeldMissRefresh(coordinator)
            coordinator.releaseState("file")
            val reopened = coordinator.acquireState("file", false)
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
            coordinator.completeLoad("cached", byte = 6)
            coordinator.refresh("cached") { error("cache unavailable") }
            assertEquals(AttachmentTransferState.Available, coordinator.state("cached", false).value)
        }

    @Test
    fun releasedObserverStateIsRetiredWhenNoTransferIsActive() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", false)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.Remote, coordinator.state("file", false).value)
            coordinator.releaseState("file")
            assertEquals(AttachmentTransferState.Resolving, coordinator.acquireState("file", false).value)
        }

    @Test
    fun releasedObserverStateSurvivesUntilItsActiveTransferCompletes() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", false)
            val release = CompletableDeferred<Unit>()
            val transfer = coordinator.startHeldLoad(byte = 7, release = release)
            coordinator.releaseState("file")
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            release.complete(Unit)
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

    @Test
    fun previouslyAvailableBodyMissingFromCacheRequiresExplicitRetry() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", true)
            coordinator.refresh("file") { error("temporarily unreadable") }
            assertEquals(AttachmentTransferState.Available, state.value)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.NotRetained, state.value)
            assertFalse(shouldStartAttachmentDownload(state.value, true, 1uL, mine = false))
            assertTrue(canRequestAttachmentOpen(state.value, 1uL, mine = false))
            coordinator.refresh("file") { false }
            coordinator.refresh("file") { error("temporarily unreadable") }
            assertEquals(AttachmentTransferState.NotRetained, state.value)
            coordinator.completeLoad(byte = 3)
            assertEquals(AttachmentTransferState.Available, state.value)
        }

    @Test
    fun completedButUnretainedDownloadDoesNotPresentAsCached() =
        withCoordinator { coordinator ->
            coordinator.completeLoad(byte = 3, retained = false)
            assertEquals(AttachmentTransferState.NotRetained, coordinator.state("file", false).value)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.NotRetained, coordinator.state("file", false).value)
        }

    @Test
    fun cancelWithoutALiveOwnerPublishesCancelledFromEveryInProgressState() =
        withCoordinator { coordinator ->
            coordinator.acquireState("resolving", false)
            coordinator.cancel("resolving")(true)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("resolving", false).value)
            coordinator.acquireState("remote", false)
            coordinator.refresh("remote") { false }
            assertEquals(AttachmentTransferState.Remote, coordinator.state("remote", false).value)
            coordinator.cancel("remote")(true)
            assertEquals(
                "a key that is not transferring has nothing to cancel",
                AttachmentTransferState.Remote,
                coordinator.state("remote", false).value,
            )
            coordinator.cancel("never-seen")(true)
            assertEquals(AttachmentTransferState.Resolving, coordinator.acquireState("never-seen", false).value)
        }

    @Test
    fun cancelDuringTransferCancelsJoinersAndPublishesCancelled() =
        withCoordinator { coordinator ->
            coordinator.acquireState("file", false)
            val transfer = coordinator.startHeldLoad(byte = 1)
            assertSame(transfer, coordinator.request("file", load = { error("never used") }) { true })
            assertEquals(AttachmentTransferState.Downloading, coordinator.state("file", false).value)
            coordinator.cancel("file")(true)
            assertTrue(runCatching { transfer.await() }.exceptionOrNull() is CancellationException)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            val restarted = coordinator.request("file", load = { byteArrayOf(2) }) { true }
            assertNotSame(transfer, restarted)
            assertEquals(byteArrayOf(2).toList(), restarted.await().toList())
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun cancellationWaitsForNativeAcknowledgement() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", false)
            val transfer = coordinator.startHeldLoad(byte = 1)
            val acknowledge = coordinator.cancel("file")
            assertTrue(runCatching { transfer.await() }.exceptionOrNull() is CancellationException)
            assertEquals(AttachmentTransferState.Downloading, state.value)
            acknowledge(false)
            assertEquals(AttachmentTransferState.Failed, state.value)
            acknowledge(true)
            assertEquals(AttachmentTransferState.Cancelled, state.value)
        }

    @Test
    fun lateCancellationAcknowledgementCannotOverwriteRetry() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", false)
            val acknowledge = coordinator.cancel("file")
            val release = CompletableDeferred<Unit>()
            val retry = coordinator.startHeldLoad(byte = 2, release = release)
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
            coordinator.acquireState("file", false)
            coordinator.completeLoad(byte = 9)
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
            coordinator.acquireState("file", false)
            val (staleRefresh, releaseProbe) = startHeldMissRefresh(coordinator)
            coordinator.cancel("file")(true)
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            releaseProbe.complete(Unit)
            staleRefresh.await()
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            coordinator.refresh("file") { false }
            assertEquals(AttachmentTransferState.Cancelled, coordinator.state("file", false).value)
            coordinator.refresh("file") { true }
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    @Test
    fun scopeTeardownStillRestoresTheStateBeforeTheDownload() =
        withCoordinator { coordinator ->
            val state = coordinator.acquireState("file", false)
            coordinator.startHeldLoad(byte = 1).cancel()
            assertEquals(AttachmentTransferState.Remote, state.value)
        }

    @Test
    fun cancelledAttachmentsDoNotAutomaticallyRestart() {
        assertFalse(shouldStartAttachmentDownload(AttachmentTransferState.Cancelled, true, 1uL, mine = false))
        assertTrue(
            "a tap must still be able to download a cancelled attachment again",
            canRequestAttachmentOpen(AttachmentTransferState.Cancelled, sourceEpoch = 1uL, mine = false),
        )
    }

    @Test
    fun failedDownloadCanBeRetriedManually() =
        withCoordinator { coordinator ->
            runCatching { coordinator.request("file", load = { error("permanent") }) { false }.await() }
            assertEquals(AttachmentTransferState.Failed, coordinator.state("file", false).value)
            assertEquals(byteArrayOf(4).toList(), coordinator.completeLoad(byte = 4).toList())
            assertEquals(AttachmentTransferState.Available, coordinator.state("file", false).value)
        }

    private suspend fun AttachmentTransferCoordinator.completeLoad(
        key: String = "file",
        byte: Byte,
        retained: Boolean = true,
    ): ByteArray = request(key, load = { byteArrayOf(byte) }) { retained }.await()

    private fun AttachmentTransferCoordinator.startHeldLoad(
        key: String = "file",
        byte: Byte = 1,
        release: CompletableDeferred<Unit> = CompletableDeferred(),
    ): Deferred<ByteArray> =
        request(key, load = {
            release.await()
            byteArrayOf(byte)
        }) { true }

    private suspend fun CoroutineScope.startHeldMissRefresh(
        coordinator: AttachmentTransferCoordinator,
        key: String = "file",
    ): Pair<Deferred<Unit>, CompletableDeferred<Unit>> {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val refresh =
            async {
                coordinator.refresh(key) {
                    started.complete(Unit)
                    release.await()
                    false
                }
            }
        started.await()
        return refresh to release
    }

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
