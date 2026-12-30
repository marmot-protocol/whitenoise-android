package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.CapabilityFallbackServiceRequests
import dev.ipf.whitenoise.android.notifications.ForegroundStartTrigger
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapCoordinator
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapDiagnostic
import dev.ipf.whitenoise.android.notifications.NotificationBootstrapHost
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeBootstrapAction
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeRetryPolicy
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeSupervisionOutcome
import dev.ipf.whitenoise.android.notifications.NotificationRuntimeSupervisor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies intermediate bootstrap exhaustion invalidates AppState readiness before a waiting Local cutover runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class LocalCutoverIntermediateExhaustionTest : NotificationDeliveryModeTestBase() {
    /** A Local cutover acquiring the sync lock after exhaustion and before recovery cannot disable native push. */
    @Test
    fun localCutoverWaitingOnSyncLockAbortsWhenIntermediateExhaustionInvalidatesReadiness() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = true)
            val syncLock = fixture.appState.notificationDelivery.nativePushSyncMutex
            val host = IntermediateExhaustionHost(fixture.appState)
            syncLock.lock()
            var lockHeld = true
            try {
                fixture.bootstrap()
                val cutover = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgedGeneration = platform.starts.last()
                host.acknowledgeReady(acknowledgedGeneration)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(acknowledgedGeneration)
                        ?: error("Local acknowledgement was not accepted")
                val bootstrapJob =
                    async(Dispatchers.Main.immediate) {
                        NotificationBootstrapCoordinator(host).run(
                            initialTrigger = ForegroundStartTrigger.SystemWake,
                            bootstrapStartId = 1,
                            stopWhenFinished = false,
                        )
                    }
                fixture.awaitOnMain {
                    host.handoffInvalidated.await()
                    host.roundTwoStarted.await()
                }
                assertTrue(host.capabilityFallbackRequests.register(PENDING_GENERATION).isEmpty())
                syncLock.unlock()
                lockHeld = false
                val cutoverSucceeded = fixture.awaitOnMain { cutover.await().also { acknowledgement.join() } }
                assertFalse(cutoverSucceeded)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.nativePushSettingWrites.isEmpty())
                host.releaseRecovery.complete(Unit)
                val finalAction = fixture.awaitOnMain { bootstrapJob.await() }
                assertEquals(NotificationRuntimeBootstrapAction.Finish, finalAction)
                assertEquals(listOf(acknowledgedGeneration), host.unavailableGenerations)
                assertEquals(listOf(PENDING_GENERATION), host.startedGenerations)
            } finally {
                host.releaseRecovery.complete(Unit)
                if (lockHeld) syncLock.unlock()
                fixture.close()
            }
        }

    /** A Local cutover joining while durablePushSyncPending is suspended waits for follow-up recovery. */
    @Test
    fun localCutoverJoiningDuringSuspendedDurableSyncReadWaitsForFollowUpRecovery() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = true)
            val host = SuspendedDurableReadHost(fixture.appState)
            try {
                fixture.bootstrap()
                host.capabilityFallbackRequests.onRuntimeStarted()
                val bootstrapJob =
                    async(Dispatchers.Main.immediate) {
                        NotificationBootstrapCoordinator(host).run(
                            initialTrigger = ForegroundStartTrigger.PushWake,
                            bootstrapStartId = 1,
                            stopWhenFinished = true,
                        )
                    }
                fixture.awaitOnMain { host.durableReadEntered.await() }
                val cutover = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val joinedGeneration = platform.starts.last()
                assertTrue(
                    "Local join during suspended durable read must not receive an immediate acknowledgement",
                    host.capabilityFallbackRequests.register(joinedGeneration).isEmpty(),
                )
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.nativePushSettingWrites.isEmpty())
                host.releaseDurableRead.complete(false)
                fixture.awaitOnMain { host.roundTwoStarted.await() }
                assertFalse(cutover.isCompleted)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                host.releaseRecovery.complete(Unit)
                val cutoverSucceeded = fixture.awaitOnMain { cutover.await() }
                val finalAction = fixture.awaitOnMain { bootstrapJob.await() }
                assertTrue(cutoverSucceeded)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(NotificationRuntimeBootstrapAction.Finish, finalAction)
                assertEquals(
                    listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                    host.roundTriggers,
                )
                assertEquals(listOf(joinedGeneration), host.startedGenerations)
            } finally {
                host.releaseDurableRead.complete(false)
                host.releaseRecovery.complete(Unit)
                fixture.close()
            }
        }

    private suspend fun <T> NotificationBootstrapTestFixture.awaitOnMain(block: suspend () -> T): T =
        runWithMainLooperPumping { withTimeout(5_000L) { block() } }

    private class SuspendedDurableReadHost(
        private val appState: WhiteNoiseAppState,
    ) : NotificationBootstrapHost {
        private val pushSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        private val runtimeSupervisor =
            NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}
        private var round = 0

        val durableReadEntered = CompletableDeferred<Unit>()
        val releaseDurableRead = CompletableDeferred<Boolean>()
        val roundTwoStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()

        override val latestStartId = 1
        override val pendingPushWakeGeneration = 1L
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override val pendingNativePushRegistrationSync = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        /** Notifications count as allowed here, so the saved choice alone answers. */
        override suspend fun keepConnectedMayRun() = appState.backgroundConnectionEnabled

        val roundTriggers = mutableListOf<ForegroundStartTrigger>()
        val startedGenerations = mutableListOf<Long>()

        override suspend fun durablePushSyncPending(): Boolean {
            durableReadEntered.complete(Unit)
            return releaseDurableRead.await()
        }

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            round += 1
            roundTriggers += trigger
            val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
            return supervisor.superviseAttempt(
                recoveryAllowed = { true },
                startRuntime = {
                    if (round == 1) {
                        false
                    } else {
                        roundTwoStarted.complete(Unit)
                        releaseRecovery.await()
                        true
                    }
                },
            )
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) {
            startedGenerations += generations
            generations.forEach(appState::onNativePushFallbackRuntimeStarted)
        }

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
            generations.forEach(appState::onNativePushFallbackRuntimeUnavailable)
        }

        /** These cases do not look at the stalled state. */
        override fun onConnectionStalled(stalled: Boolean) = Unit

        /** No further start command arrives in these cases. */
        override suspend fun awaitNextStart() = awaitCancellation()

        override fun recordPendingPushWakeCatchUp() = Unit

        override fun releaseConnection(startId: Int) = Unit

        override fun onDiagnostic(
            event: NotificationBootstrapDiagnostic,
            attempts: Int,
        ) = Unit
    }

    private class IntermediateExhaustionHost(
        private val appState: WhiteNoiseAppState,
    ) : NotificationBootstrapHost {
        private val runtimeSupervisor =
            NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}
        private var round = 0

        val handoffInvalidated = CompletableDeferred<Unit>()
        val roundTwoStarted = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()

        override var latestStartId = 1
        override val pendingPushWakeGeneration = 0L
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override val pendingNativePushRegistrationSync = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        /** Notifications count as allowed here, so the saved choice alone answers. */
        override suspend fun keepConnectedMayRun() = appState.backgroundConnectionEnabled

        val startedGenerations = mutableListOf<Long>()
        val unavailableGenerations = mutableListOf<Long>()

        fun acknowledgeReady(generation: Long) {
            capabilityFallbackRequests.register(generation)
            assertEquals(setOf(generation), capabilityFallbackRequests.onRuntimeStarted())
        }

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            round += 1
            if (round == 1) latestStartId = 2
            return runtimeSupervisor.superviseAttempt(
                recoveryAllowed = { true },
                startRuntime = {
                    if (round == 1) {
                        error("receiver down")
                    } else {
                        roundTwoStarted.complete(Unit)
                        releaseRecovery.await()
                        true
                    }
                },
            )
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) {
            startedGenerations += generations
        }

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
            unavailableGenerations += generations
            generations.forEach(appState::onNativePushFallbackRuntimeUnavailable)
            handoffInvalidated.complete(Unit)
        }

        /** These cases do not look at the stalled state. */
        override fun onConnectionStalled(stalled: Boolean) = Unit

        /** No further start command arrives in these cases. */
        override suspend fun awaitNextStart() = awaitCancellation()

        override fun recordPendingPushWakeCatchUp() = Unit

        override fun releaseConnection(startId: Int) = Unit

        override fun onDiagnostic(
            event: NotificationBootstrapDiagnostic,
            attempts: Int,
        ) = Unit
    }

    private companion object {
        const val PENDING_GENERATION = 99L
    }
}
