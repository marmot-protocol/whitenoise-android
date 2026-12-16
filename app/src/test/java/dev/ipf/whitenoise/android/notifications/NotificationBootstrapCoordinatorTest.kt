package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real [NotificationBootstrapCoordinator] across push-wake, fallback, and Keep Connected races. */
class NotificationBootstrapCoordinatorTest {
    /** An in-flight Keep Connected toggle recovers under the 4-attempt supervisor via the real coordinator. */
    @Test
    fun inFlightUserToggleRecoversUnderFourAttemptSupervisorAfterPushWakeExhaustion() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingUserOwnedStart = true
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt == 1) error("transient")
                        true
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.UserToggle),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 2), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(1L, host.completedPushWakeGeneration)
            assertFalse(host.pendingUserOwnedStart)
            assertTrue(host.catchUpSchedules >= 1)
            assertTrue(host.releasedStartIds.isEmpty())
            assertFalse(host.userOwnedFailureReconciled)
        }

    /** Persistent failure after handoff reconciles Keep Connected failure and releases the foreground record. */
    @Test
    fun inFlightUserToggleReconcilesAndReleasesWhenFollowUpFourAttemptRoundExhausts() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingUserOwnedStart = true
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, _, _ -> error("persistent") },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.UserToggle),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 4), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.StopAfterExhaustion, host.finalAction)
            assertFalse(host.pendingUserOwnedStart)
            assertTrue(host.userOwnedFailureReconciled)
            assertEquals(listOf(2), host.releasedStartIds)
        }

    /** Capability fallback runs under the 4-attempt supervisor and notifies unavailable only on terminal failure. */
    @Test
    fun inFlightCapabilityFallbackRunsUnderFourAttemptSupervisorAndNotifiesUnavailableOnlyOnTerminalFailure() =
        runTest {
            val recovered =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.capabilityFallbackRequests.register(7L)
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt < 3) error("transient")
                        true
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                recovered.roundTriggers,
            )
            assertEquals(listOf(1, 3), recovered.roundAttempts)
            assertEquals(listOf(7L), recovered.fallbackStarted)
            assertTrue(recovered.fallbackUnavailable.isEmpty())
            assertTrue(recovered.releasedStartIds.isEmpty())

            val exhaustedFallback =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.capabilityFallbackRequests.register(9L)
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, _, _ -> error("persistent") },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                exhaustedFallback.roundTriggers,
            )
            assertEquals(listOf(1, 4), exhaustedFallback.roundAttempts)
            assertTrue(exhaustedFallback.fallbackStarted.isEmpty())
            assertEquals(listOf(9L), exhaustedFallback.fallbackUnavailable)
            assertEquals(listOf(1), exhaustedFallback.releasedStartIds)
            assertFalse(exhaustedFallback.userOwnedFailureReconciled)
        }

    /** An in-flight native-push sync drains under the 4-attempt supervisor and releases the one-shot connection. */
    @Test
    fun inFlightNativePushSyncRunsUnderFourAttemptSupervisorAfterPushWakeExhaustion() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingNativePushRegistrationSync = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt == 1) error("transient")
                        true
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 2), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertFalse(host.pendingNativePushRegistrationSync)
            assertEquals(listOf(2), host.releasedStartIds)
        }

    /** A second push wake deferred under backoff never falsely reports Started and hands off to queued work. */
    @Test
    fun twoWakeDeferredBackoffDoesNotFalselyAcknowledgeFallbackOrStrandKeepConnected() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 3
                            state.pendingPushWakeGeneration = 2L
                            state.pendingUserOwnedStart = true
                            state.backgroundConnectionEnabled = true
                            state.capabilityFallbackRequests.register(19L)
                        }
                    },
                    attemptBehavior = { round, _, attempt ->
                        when {
                            round == 1 -> error("wake A failed and set backoff")
                            round == 2 -> false
                            attempt == 1 -> error("transient non-push failure")
                            else -> true
                        }
                    },
                )

            assertEquals(
                listOf(
                    ForegroundStartTrigger.PushWake,
                    ForegroundStartTrigger.PushWake,
                    ForegroundStartTrigger.UserToggle,
                ),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 1, 2), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(2L, host.completedPushWakeGeneration)
            assertFalse(host.pendingUserOwnedStart)
            assertEquals(listOf(19L), host.fallbackStarted)
            assertTrue(host.fallbackUnavailable.isEmpty())
            assertTrue(host.releasedStartIds.isEmpty())
        }

    /** Intermediate exhaustion invalidates acknowledged generations while keeping fresh joins waiting. */
    @Test
    fun intermediateExhaustionClearsCachedFallbackReadinessBeforeSuccessorRoundStarts() =
        runTest {
            var earlyAckOnJoin = emptySet<Long>()
            val host =
                runCoordinatorScenario(
                    initialTrigger = ForegroundStartTrigger.SystemWake,
                    initialPushWakeGeneration = 0L,
                    stopWhenFinished = false,
                    setup = { state ->
                        state.backgroundConnectionEnabled = true
                        state.capabilityFallbackRequests.register(15L)
                        state.capabilityFallbackRequests.onRuntimeStarted()
                    },
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                        } else if (round == 2) {
                            earlyAckOnJoin = state.capabilityFallbackRequests.register(27L)
                        }
                    },
                    attemptBehavior = { round, _, _ ->
                        if (round == 1) error("initial round exhausted")
                        true
                    },
                )

            assertTrue("a fallback joining during recovery must not acknowledge early", earlyAckOnJoin.isEmpty())
            assertEquals(listOf(4, 1), host.roundAttempts)
            assertEquals(listOf(15L), host.fallbackUnavailable)
            assertEquals(listOf(27L), host.fallbackStarted)
            assertTrue(host.releasedStartIds.isEmpty())
        }

    /** Cached readiness is cleared and acknowledged generations invalidated before durablePushSyncPending suspends. */
    @Test
    fun deferredPushWakeClearsCachedReadinessBeforeDurableSyncReadSuspends() =
        runTest {
            var earlyAckDuringSuspendedRead = emptySet<Long>()
            var invalidatedBeforeRead = emptyList<Long>()
            val host =
                runCoordinatorScenario(
                    setup = { state ->
                        state.capabilityFallbackRequests.register(11L)
                        state.capabilityFallbackRequests.onRuntimeStarted()
                        state.onDurableSyncCheck = {
                            invalidatedBeforeRead = state.fallbackUnavailable.toList()
                            earlyAckDuringSuspendedRead = state.capabilityFallbackRequests.register(22L)
                            false
                        }
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { round, _, _ -> round > 1 },
                )

            assertEquals(listOf(11L), invalidatedBeforeRead)
            assertTrue(
                "a Local join during the suspended durable read must not acknowledge immediately",
                earlyAckDuringSuspendedRead.isEmpty(),
            )
            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                host.roundTriggers,
            )
            assertEquals(listOf(22L), host.fallbackStarted)
            assertEquals(listOf(11L), host.fallbackUnavailable)
        }

    /** A deferred push wake still runs a non-push follow-up when only the durable sync flag is set. */
    @Test
    fun deferredPushWakeWithDurableSyncFlagAndClearInMemoryFlagRunsNonPushFollowUp() =
        runTest {
            var durableSyncDrained = false
            val host =
                runCoordinatorScenario(
                    setup = { state ->
                        state.durableNativePushSyncPending = true
                        state.pendingNativePushRegistrationSync = false
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { round, _, _ ->
                        if (round == 1) {
                            false
                        } else {
                            durableSyncDrained = true
                            true
                        }
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 1), host.roundAttempts)
            assertTrue(durableSyncDrained)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(listOf(1), host.releasedStartIds)
        }

    /** An exhausted push wake also runs a non-push follow-up when only the durable sync flag is set. */
    @Test
    fun exhaustedPushWakeWithDurableSyncFlagAndClearInMemoryFlagRunsNonPushFollowUp() =
        runTest {
            var durableSyncDrained = false
            val host =
                runCoordinatorScenario(
                    setup = { state ->
                        state.durableNativePushSyncPending = true
                        state.pendingNativePushRegistrationSync = false
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { round, _, attempt ->
                        if (round == 1 || attempt == 1) error("transient")
                        durableSyncDrained = true
                        true
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                host.roundTriggers,
            )
            assertEquals(listOf(1, 2), host.roundAttempts)
            assertTrue(durableSyncDrained)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(listOf(1), host.releasedStartIds)
        }

    /** A solitary push wake failing with no queued work finishes, notifies unavailable, and releases foreground. */
    @Test
    fun solitaryPushWakeExhaustionFinishesReleasesAndNotifiesUnavailable() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { _, _, _ -> error("push failed") },
                )

            assertEquals(listOf(ForegroundStartTrigger.PushWake), host.roundTriggers)
            assertEquals(listOf(1), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(1L, host.completedPushWakeGeneration)
            assertTrue(host.unavailableCalls > 0)
            assertEquals(listOf(1), host.releasedStartIds)
            assertFalse(host.userOwnedFailureReconciled)
        }

    /** A solitary deferred push wake finishes cleanly, notifies unavailable, and releases without exhaustion logs. */
    @Test
    fun solitaryDeferredPushWakeFinishesAndReleasesWithoutLoggingExhausted() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { _, _, _ -> false },
                )

            assertEquals(listOf(ForegroundStartTrigger.PushWake), host.roundTriggers)
            assertEquals(listOf(1), host.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
            assertEquals(1L, host.completedPushWakeGeneration)
            assertTrue(host.unavailableCalls > 0)
            assertEquals(listOf(1), host.releasedStartIds)
            assertTrue(host.diagnostics.isEmpty())
        }

    /** Drives the real [NotificationBootstrapCoordinator] with real 1-attempt and 4-attempt supervisors. */
    private suspend fun runCoordinatorScenario(
        initialTrigger: ForegroundStartTrigger = ForegroundStartTrigger.PushWake,
        initialPushWakeGeneration: Long = 1L,
        stopWhenFinished: Boolean = true,
        setup: (FakeBootstrapHost) -> Unit = {},
        onRoundStart: (round: Int, state: FakeBootstrapHost) -> Unit,
        attemptBehavior: (round: Int, trigger: ForegroundStartTrigger, attempt: Int) -> Boolean,
    ): FakeBootstrapHost {
        val host = FakeBootstrapHost(initialPushWakeGeneration, onRoundStart, attemptBehavior)
        setup(host)
        host.finalAction =
            NotificationBootstrapCoordinator(host).run(
                initialTrigger = initialTrigger,
                bootstrapStartId = 1,
                stopWhenFinished = stopWhenFinished,
            )
        return host
    }

    private class FakeBootstrapHost(
        initialPushWakeGeneration: Long,
        private val onRoundStart: (round: Int, state: FakeBootstrapHost) -> Unit,
        private val attemptBehavior: (round: Int, trigger: ForegroundStartTrigger, attempt: Int) -> Boolean,
    ) : NotificationBootstrapHost {
        private val pushSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        private val runtimeSupervisor =
            NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}
        private var round = 0

        override var latestStartId = 1
        override var pendingPushWakeGeneration = initialPushWakeGeneration
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override var pendingNativePushRegistrationSync = false
        var durableNativePushSyncPending = false
        var onDurableSyncCheck: (suspend () -> Boolean)? = null
        override var backgroundConnectionEnabled = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        override suspend fun durablePushSyncPending() = onDurableSyncCheck?.invoke() ?: durableNativePushSyncPending

        val roundTriggers = mutableListOf<ForegroundStartTrigger>()
        val roundAttempts = mutableListOf<Int>()
        val fallbackStarted = mutableListOf<Long>()
        val fallbackUnavailable = mutableListOf<Long>()
        val releasedStartIds = mutableListOf<Int>()
        val diagnostics = mutableListOf<Pair<NotificationBootstrapDiagnostic, Int>>()
        var catchUpSchedules = 0
        var unavailableCalls = 0
        var userOwnedFailureReconciled = false
        lateinit var finalAction: NotificationRuntimeBootstrapAction

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            round += 1
            require(round <= 6) { "bootstrap coordinator failed to terminate" }
            roundTriggers += trigger
            onRoundStart(round, this)
            var attempts = 0
            val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
            val outcome =
                supervisor.superviseAttempt(
                    recoveryAllowed = { true },
                    startRuntime = {
                        attempts += 1
                        val started = attemptBehavior(round, trigger, attempts)
                        if (started) pendingNativePushRegistrationSync = false
                        started
                    },
                )
            roundAttempts += attempts
            return outcome
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) {
            fallbackStarted += generations
        }

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
            unavailableCalls += 1
            fallbackUnavailable += generations
        }

        override fun onUserOwnedRuntimeExhausted() {
            userOwnedFailureReconciled = true
        }

        override fun recordPendingPushWakeCatchUp() {
            catchUpSchedules += 1
        }

        override fun releaseConnection(startId: Int) {
            if (startId !in releasedStartIds) releasedStartIds += startId
        }

        override fun onDiagnostic(
            event: NotificationBootstrapDiagnostic,
            attempts: Int,
        ) {
            diagnostics += event to attempts
        }
    }
}
