package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.AttachmentDownloadIntentStore
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentInstallerHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentInstallerHandoffRequest
import dev.ipf.whitenoise.android.state.AttachmentOpenRequest
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.attachmentOpenChatSelectionMatches
import dev.ipf.whitenoise.android.state.attachmentOpenDestinationVisible
import dev.ipf.whitenoise.android.state.newAttachmentOpenNavigationGeneration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentOpenLifecycleTest {
    /** Route changes preserve APK intent; only app foreground gates its dispatch. */
    @Test
    fun installerHandoffSurvivesRouteChangeButDefersInTheBackground() =
        runTest {
            val preferences =
                ApplicationProvider
                    .getApplicationContext<Context>()
                    .getSharedPreferences("attachment-installer-lifecycle-test", Context.MODE_PRIVATE)
            preferences.edit().clear().commit()
            val store = AttachmentDownloadIntentStore(preferences)
            val transfer =
                AttachmentTransferRequest(
                    accountRef = "account-a",
                    groupIdHex = "ab".repeat(16),
                    messageIdHex = "cd".repeat(32),
                    attachmentIndex = 0,
                )
            val request = AttachmentInstallerHandoffRequest(transfer, sourceEpoch = 7uL)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            var foreground = false
            try {
                assertTrue(store.markInstallerHandoff(request))
                store.retainOpenIntentsForDestination(
                    AttachmentOpenRequest(transfer.copy(accountRef = "account-b"), 9L).destination,
                )
                val coordinator =
                    AttachmentInstallerHandoffCoordinator(
                        intentStore = store,
                        scope = scope,
                        enqueue = { _, priority -> assertEquals(AttachmentDownloadPriority.Interactive, priority) },
                        foregroundEligible = { foreground },
                        persistence = dispatcher,
                    )

                assertNull(coordinator.pending())
                testScheduler.runCurrent()
                assertEquals(request, coordinator.pending())
                assertFalse(coordinator.canDispatch(request))
                foreground = true
                assertTrue(coordinator.canDispatch(request))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun externalDispatchRequiresTheExactVisibleNavigationSession() {
        val transfer =
            AttachmentTransferRequest(
                accountRef = "account-a",
                groupIdHex = "ab".repeat(32),
                messageIdHex = "cd".repeat(32),
                attachmentIndex = 0,
            )
        val request = AttachmentOpenRequest(transfer, navigationGeneration = 7L)
        assertTrue(
            attachmentOpenDestinationVisible(
                selectedDestination = request.destination,
                request = request,
                appInForeground = true,
                activeAccountRef = transfer.accountRef,
                activeGroupIdHex = transfer.groupIdHex,
            ),
        )
        assertFalse(
            attachmentOpenDestinationVisible(
                selectedDestination = request.destination.copy(navigationGeneration = 8L),
                request = request,
                appInForeground = true,
                activeAccountRef = transfer.accountRef,
                activeGroupIdHex = transfer.groupIdHex,
            ),
        )
        assertFalse(
            attachmentOpenDestinationVisible(
                selectedDestination = request.destination,
                request = request,
                appInForeground = true,
                activeAccountRef = "account-b",
                activeGroupIdHex = transfer.groupIdHex,
            ),
        )
        assertFalse(
            attachmentOpenDestinationVisible(
                selectedDestination = request.destination,
                request = request,
                appInForeground = true,
                activeAccountRef = transfer.accountRef,
                activeGroupIdHex = "ef".repeat(32),
            ),
        )
    }

    @Test
    fun coldNavigationSessionsCannotReuseLegacyOrAnotherSessionsGeneration() {
        val first = newAttachmentOpenNavigationGeneration(UUID(1L, 2L))
        val second = newAttachmentOpenNavigationGeneration(UUID(4L, 8L))
        assertTrue(first < 0L)
        assertTrue(second < 0L)
        assertNotEquals(first, second)
        assertNotEquals(0L, first)
        assertNotEquals(1L, first)
    }

    @Test
    fun attachmentOpenSelectionNeverTreatsMissingRouteSlotsAsAVisibleChat() {
        assertFalse(attachmentOpenChatSelectionMatches(null, null))
        assertFalse(attachmentOpenChatSelectionMatches("chat-a", null))
        assertFalse(attachmentOpenChatSelectionMatches(null, "chat-a"))
        assertFalse(attachmentOpenChatSelectionMatches("chat-a", "chat-b"))
        assertTrue(attachmentOpenChatSelectionMatches("chat-a", "chat-a"))
    }

    @Test
    fun pendingOpenWaitsUntilTheOwningLifecycleResumes() =
        runTest {
            val owner = AttachmentLifecycleOwner().apply { moveTo(Lifecycle.Event.ON_START) }
            val resumed =
                async(start = CoroutineStart.UNDISPATCHED) {
                    owner.lifecycle.awaitResumedOrDestroyed()
                }

            assertFalse(resumed.isCompleted)
            owner.moveTo(Lifecycle.Event.ON_RESUME)
            assertTrue(resumed.await())
        }

    @Test
    fun destroyingTheOwningLifecycleDoesNotDispatchTheOpen() =
        runTest {
            val owner = AttachmentLifecycleOwner().apply { moveTo(Lifecycle.Event.ON_START) }
            val resumed =
                async(start = CoroutineStart.UNDISPATCHED) {
                    owner.lifecycle.awaitResumedOrDestroyed()
                }

            owner.moveTo(Lifecycle.Event.ON_DESTROY)
            assertFalse(resumed.await())
        }

    @Test
    fun aDownloadIntentIsRetiredOnceAcrossRecreatedOwners() =
        runTest {
            var intentAvailable = true

            suspend fun settle(): Boolean =
                settleAttachmentDownloadIntent(
                    awaitReady = {},
                    consume = { intentAvailable.also { intentAvailable = false } },
                )

            assertTrue(settle())
            assertFalse(settle())
            assertFalse(intentAvailable)
        }

    @Test
    fun aDownloadIntentIsRetiredOnlyOnceTheBytesAreReady() =
        runTest {
            val ready = CompletableDeferred<Unit>()
            var consumeCount = 0
            val settling =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settleAttachmentDownloadIntent(
                        awaitReady = { ready.await() },
                        consume = {
                            consumeCount++
                            true
                        },
                    )
                }

            assertFalse(settling.isCompleted)
            assertEquals(0, consumeCount)
            ready.complete(Unit)

            assertTrue(settling.await())
            assertEquals(1, consumeCount)
        }

    /** Once the bytes are ready, a leaving owner's cancellation cannot strand the intent mid-retirement. */
    @Test
    fun cancellationAfterReadinessStillRetiresTheDownloadIntent() =
        runTest {
            val consumeStarted = CompletableDeferred<Unit>()
            val releaseConsume = CompletableDeferred<Unit>()
            var consumed = false
            val settling =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settleAttachmentDownloadIntent(
                        awaitReady = {},
                        consume = {
                            consumeStarted.complete(Unit)
                            releaseConsume.await()
                            consumed = true
                            true
                        },
                    )
                }

            consumeStarted.await()
            settling.cancel()
            releaseConsume.complete(Unit)
            settling.join()
            assertTrue(consumed)
        }

    @Test
    fun failedDispatchRestoresTheClaimedIntentForALaterOwner() =
        runTest {
            var intentAvailable = true
            var restoreCount = 0

            val failure =
                runCatching {
                    claimAndDispatchAttachmentOpen(
                        claim = { Unit.takeIf { intentAvailable.also { intentAvailable = false } } },
                        restore = {
                            restoreCount++
                            intentAvailable = true
                        },
                        dispatch = { error("viewer launch failed") },
                    )
                }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertTrue(intentAvailable)
            assertEquals(1, restoreCount)
        }

    @Test
    fun reportedDispatchFailureRestoresTheIntentWithoutEscapingTheEffect() =
        runTest {
            var intentAvailable = true
            var reportedFailure: Throwable? = null

            val dispatched =
                claimAndDispatchAttachmentOpenReportingFailure(
                    claim = { Unit.takeIf { intentAvailable.also { intentAvailable = false } } },
                    restore = { intentAvailable = true },
                    dispatch = { error("viewer launch failed") },
                    onFailure = { reportedFailure = it },
                )

            assertFalse(dispatched)
            assertTrue(intentAvailable)
            assertTrue(reportedFailure is IllegalStateException)
        }

    @Test
    fun foregroundFailureThenDurableCompletionDispatchesThePendingOpenExactlyOnce() =
        runTest {
            val transferState = MutableStateFlow(AttachmentTransferState.Failed)
            val freshAvailability = Channel<Unit>(Channel.RENDEZVOUS)
            var materializeAttempts = 0
            var waitingForWorker = false
            var failureCount = 0
            var intentAvailable = true
            var dispatchCount = 0
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    val artifact =
                        materializePersistedAttachmentOpen(
                            materialize = {
                                materializeAttempts++
                                if (materializeAttempts == 1) null else "cached-file"
                            },
                            durableAvailabilityExpected = true,
                            awaitNextDurableAvailability = { freshAvailability.receive() },
                            awaitDurableWorkFinished = { awaitCancellation() },
                            isCachedAfterDurableWork = { false },
                            onWaitingForDurableAvailability = { waitingForWorker = true },
                            onTerminalFailure = { failureCount++ },
                        ) ?: return@async false
                    claimAndDispatchAttachmentOpen(
                        claim = { Unit.takeIf { intentAvailable.also { intentAvailable = false } } },
                        restore = { intentAvailable = true },
                        dispatch = {
                            assertEquals("cached-file", artifact)
                            dispatchCount++
                        },
                    )
                }

            assertTrue(waitingForWorker)
            assertFalse(opening.isCompleted)
            assertEquals(1, materializeAttempts)

            transferState.value = AttachmentTransferState.Available
            freshAvailability.send(Unit)

            assertTrue(opening.await())
            assertEquals(2, materializeAttempts)
            assertEquals(0, failureCount)
            assertEquals(1, dispatchCount)
            assertFalse(intentAvailable)

            val duplicate =
                claimAndDispatchAttachmentOpen(
                    claim = { Unit.takeIf { intentAvailable.also { intentAvailable = false } } },
                    restore = { intentAvailable = true },
                    dispatch = { dispatchCount++ },
                )
            assertFalse(duplicate)
            assertEquals(1, dispatchCount)
        }

    @Test
    fun staleAvailableStateDoesNotEndThePendingOpenBeforeAFreshCacheSignal() =
        runBlocking {
            val freshAvailability = Channel<Unit>(Channel.RENDEZVOUS)
            val secondAttempt = CompletableDeferred<Unit>()
            val thirdAttempt = CompletableDeferred<Unit>()
            var materializeAttempts = 0
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    materializePersistedAttachmentOpen(
                        materialize = {
                            materializeAttempts++
                            if (materializeAttempts == 2) secondAttempt.complete(Unit)
                            if (materializeAttempts == 3) thirdAttempt.complete(Unit)
                            if (materializeAttempts == 3) "cached-file" else null
                        },
                        durableAvailabilityExpected = true,
                        awaitNextDurableAvailability = { freshAvailability.receive() },
                        awaitDurableWorkFinished = { awaitCancellation() },
                        isCachedAfterDurableWork = { false },
                        onWaitingForDurableAvailability = {},
                        onTerminalFailure = {},
                    )
                }

            assertFalse(opening.isCompleted)
            assertEquals(1, materializeAttempts)

            freshAvailability.send(Unit)
            withTimeout(1_000) { secondAttempt.await() }
            assertFalse(opening.isCompleted)
            assertEquals(2, materializeAttempts)

            freshAvailability.send(Unit)
            withTimeout(1_000) { thirdAttempt.await() }
            assertEquals("cached-file", opening.await())
            assertEquals(3, materializeAttempts)
        }

    @Test
    fun terminalDurableFailureSettlesPendingOpenInsteadOfWaitingForUnavailableBytes() =
        runTest {
            val neverAvailable = CompletableDeferred<Unit>()
            val workerFinished = CompletableDeferred<Unit>()
            var materializeAttempts = 0
            var failureCount = 0
            var openIntentPending = true
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    materializePersistedAttachmentOpen<String>(
                        materialize = {
                            materializeAttempts++
                            null
                        },
                        durableAvailabilityExpected = true,
                        awaitNextDurableAvailability = { neverAvailable.await() },
                        awaitDurableWorkFinished = { workerFinished.await() },
                        isCachedAfterDurableWork = { false },
                        onWaitingForDurableAvailability = {},
                        onTerminalFailure = { storageFull ->
                            assertFalse("a failed download was reported as a full disk", storageFull)
                            failureCount++
                            openIntentPending = false
                        },
                    )
                }

            assertFalse(opening.isCompleted)
            workerFinished.complete(Unit)
            assertNull(opening.await())
            assertEquals(1, materializeAttempts)
            assertEquals(1, failureCount)
            assertFalse(openIntentPending)
        }

    /** A full disk ends the open on its first attempt, because no later download signal can make the copy fit. */
    @Test
    fun aFullDiskEndsThePendingOpenAtOnceAndSaysSo() =
        runTest {
            var materializeAttempts = 0
            val failures = mutableListOf<Boolean>()
            val opened =
                materializePersistedAttachmentOpen<String>(
                    materialize = {
                        materializeAttempts++
                        throw MarmotKitException.StorageFull("synthetic native reserve")
                    },
                    durableAvailabilityExpected = true,
                    awaitNextDurableAvailability = { awaitCancellation() },
                    awaitDurableWorkFinished = { awaitCancellation() },
                    isCachedAfterDurableWork = { true },
                    onWaitingForDurableAvailability = { error("a full disk must not wait for a download") },
                    onTerminalFailure = { storageFull -> failures += storageFull },
                )

            assertNull(opened)
            assertEquals(1, materializeAttempts)
            assertEquals(listOf(true), failures)
        }

    @Test
    fun terminalWorkEventRechecksCacheBeforeReportingFailure() =
        runTest {
            val neverAvailable = CompletableDeferred<Unit>()
            val workerFinished = CompletableDeferred<Unit>()
            var materializeAttempts = 0
            var failureCount = 0
            val opening =
                async(start = CoroutineStart.UNDISPATCHED) {
                    materializePersistedAttachmentOpen(
                        materialize = {
                            materializeAttempts++
                            if (materializeAttempts == 2) "verified-apk" else null
                        },
                        durableAvailabilityExpected = true,
                        awaitNextDurableAvailability = { neverAvailable.await() },
                        awaitDurableWorkFinished = { workerFinished.await() },
                        isCachedAfterDurableWork = { true },
                        onWaitingForDurableAvailability = {},
                        onTerminalFailure = { failureCount++ },
                    )
                }

            workerFinished.complete(Unit)
            assertEquals("verified-apk", opening.await())
            assertEquals(2, materializeAttempts)
            assertEquals(0, failureCount)
        }

    @Test
    fun durableCompletionRestartsVisualMaterializationAndRetiresTheDownloadIntent() =
        runTest {
            val transferState = MutableStateFlow(AttachmentTransferState.Failed)
            val ready = MutableStateFlow(false)
            var ensureCount = 0
            var intentAvailable = true
            val settling =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settleAttachmentDownloadIntent(
                        awaitReady = {
                            awaitAttachmentReadyAfterDurableCompletion(
                                readiness = ready,
                                transferState = transferState,
                                ensureMaterialization = {
                                    ensureCount++
                                    ready.value = true
                                },
                            )
                        },
                        consume = { intentAvailable.also { intentAvailable = false } },
                    )
                }

            assertFalse(settling.isCompleted)
            assertEquals(0, ensureCount)
            transferState.value = AttachmentTransferState.Available

            assertTrue(settling.await())
            assertEquals(1, ensureCount)
            assertFalse(intentAvailable)
        }

    @Test(expected = CancellationException::class)
    fun dispatchCancellationStillPropagates() {
        runBlocking {
            claimAndDispatchAttachmentOpenReportingFailure(
                claim = { Unit },
                restore = {},
                dispatch = { throw CancellationException("viewer closed") },
                onFailure = { error("cancellation must not be reported as a launch failure") },
            )
        }
    }
}

private class AttachmentLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle = registry

    fun moveTo(event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_START) {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }
        registry.handleLifecycleEvent(event)
    }
}
