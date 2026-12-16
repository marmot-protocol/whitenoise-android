package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRuntimeBootstrapDecisionTest {
    @Test
    fun terminalSuccessClearsThePendingUserOwnedStart() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 4L,
                pendingUserOwnedStart = false,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        completedPushWakeGeneration = 4L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    @Test
    fun successfulPushAttemptCompletesOnlyItsCapturedGeneration() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 8L,
                pendingUserOwnedStart = false,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 2),
                snapshot =
                    idleSnapshot.copy(
                        attemptedPushWakeGeneration = 8L,
                        pendingPushWakeGeneration = 9L,
                        completedPushWakeGeneration = 7L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    @Test
    fun successfulPreWrapAttemptCannotConsumeThePostWrapWake() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 0L,
                pendingUserOwnedStart = false,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 31,
                        latestStartId = 32,
                        attemptedPushWakeGeneration = Long.MAX_VALUE,
                        pendingPushWakeGeneration = 1L,
                    ),
            ),
        )
    }

    @Test
    fun exhaustionGivesAPushQueuedDuringBackoffItsOwnBoundedRound() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 7L,
                        completedPushWakeGeneration = 5L,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionFinishesCleanlyWhenNoOtherWorkIsQueued() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                reconcileUserOwnedFailure = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 10,
                        latestStartId = 10,
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionContinuesForInFlightUserToggleKeepConnected() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = true,
                reconcileUserOwnedFailure = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 10,
                        latestStartId = 11,
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                        pendingUserOwnedStart = true,
                        backgroundConnectionEnabled = true,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionContinuesForCapabilityFallbackJoinedOnSameStartId() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                reconcileUserOwnedFailure = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 10,
                        latestStartId = 10,
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                        pendingCapabilityFallback = true,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionContinuesWhenBackgroundConnectionIsEnabled() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                reconcileUserOwnedFailure = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 10,
                        latestStartId = 10,
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                        backgroundConnectionEnabled = true,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionContinuesForPendingNativePushRegistrationSync() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                reconcileUserOwnedFailure = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 10,
                        latestStartId = 10,
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                        pendingNativePushRegistrationSync = true,
                    ),
            ),
        )
    }

    @Test
    fun pushWakeExhaustionPreWrapCannotConsumeThePostWrapWake() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 0L,
                pendingUserOwnedStart = true,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = exhausted(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 31,
                        latestStartId = 33,
                        attemptedPushWakeGeneration = Long.MAX_VALUE,
                        pendingPushWakeGeneration = 1L,
                        completedPushWakeGeneration = 0L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    @Test
    fun bootstrapRoundTriggerLeavesPushWakeLaneOnceFailedWakeAdvances() {
        assertEquals(
            ForegroundStartTrigger.PushWake,
            attemptTriggerForBootstrapRound(
                pushWakePending = true,
                pendingUserOwnedStart = true,
                initialTrigger = ForegroundStartTrigger.PushWake,
            ),
        )
        assertEquals(
            ForegroundStartTrigger.UserToggle,
            attemptTriggerForBootstrapRound(
                pushWakePending = false,
                pendingUserOwnedStart = true,
                initialTrigger = ForegroundStartTrigger.PushWake,
            ),
        )
        assertEquals(
            ForegroundStartTrigger.SystemWake,
            attemptTriggerForBootstrapRound(
                pushWakePending = false,
                pendingUserOwnedStart = false,
                initialTrigger = ForegroundStartTrigger.PushWake,
            ),
        )
        assertEquals(
            ForegroundStartTrigger.CapabilityFallback,
            attemptTriggerForBootstrapRound(
                pushWakePending = false,
                pendingUserOwnedStart = false,
                initialTrigger = ForegroundStartTrigger.CapabilityFallback,
            ),
        )
    }

    @Test
    fun inFlightUserToggleRecoversUnderFourAttemptSupervisorAfterPushWakeExhaustion() =
        runTest {
            val result =
                runLoopScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingUserOwnedStart = true
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt == 1) error("transient")
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.UserToggle),
                result.roundTriggers,
            )
            assertEquals(listOf(1, 2), result.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, result.finalAction)
            assertEquals(1L, result.completedPushWakeGeneration)
            assertFalse(result.pendingUserOwnedStart)
            assertEquals(1, result.catchUpSchedules)
            assertFalse(result.connectionReleased)
            assertFalse(result.userOwnedFailureReconciled)
        }

    @Test
    fun inFlightUserToggleReconcilesAndReleasesWhenFollowUpFourAttemptRoundExhausts() =
        runTest {
            val result =
                runLoopScenario(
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
                result.roundTriggers,
            )
            assertEquals(listOf(1, 4), result.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.StopAfterExhaustion, result.finalAction)
            assertFalse(result.pendingUserOwnedStart)
            assertTrue(result.userOwnedFailureReconciled)
            assertTrue(result.connectionReleased)
        }

    @Test
    fun inFlightCapabilityFallbackRunsUnderFourAttemptSupervisorAndNotifiesUnavailableOnlyOnTerminalFailure() =
        runTest {
            val recovered =
                runLoopScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.capabilityFallbackRequests.register(7L)
                            state.backgroundConnectionEnabled = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt < 3) error("transient")
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                recovered.roundTriggers,
            )
            assertEquals(listOf(1, 3), recovered.roundAttempts)
            assertEquals(listOf(7L), recovered.fallbackStarted)
            assertTrue(recovered.fallbackUnavailable.isEmpty())
            assertFalse(recovered.connectionReleased)

            val exhaustedFallback =
                runLoopScenario(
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
            assertTrue(exhaustedFallback.connectionReleased)
            assertFalse(exhaustedFallback.userOwnedFailureReconciled)
        }

    @Test
    fun inFlightNativePushSyncRunsUnderFourAttemptSupervisorAfterPushWakeExhaustion() =
        runTest {
            val result =
                runLoopScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingNativePushRegistrationSync = true
                        }
                    },
                    attemptBehavior = { _, trigger, attempt ->
                        if (trigger == ForegroundStartTrigger.PushWake || attempt == 1) error("transient")
                    },
                )

            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                result.roundTriggers,
            )
            assertEquals(listOf(1, 2), result.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, result.finalAction)
            assertFalse(result.pendingNativePushRegistrationSync)
            assertEquals(1, result.catchUpSchedules)
            assertTrue(result.connectionReleased)
        }

    @Test
    fun solitaryPushWakeExhaustionFinishesReleasesAndNotifiesUnavailable() =
        runTest {
            val result =
                runLoopScenario(
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { _, _, _ -> error("push failed") },
                )

            assertEquals(listOf(ForegroundStartTrigger.PushWake), result.roundTriggers)
            assertEquals(listOf(1), result.roundAttempts)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, result.finalAction)
            assertEquals(1L, result.completedPushWakeGeneration)
            assertEquals(1, result.catchUpSchedules)
            assertTrue(result.unavailableNotified)
            assertTrue(result.connectionReleased)
            assertFalse(result.userOwnedFailureReconciled)
        }

    @Test
    fun exhaustionDoesNotConsumeANewerServiceStartId() {
        assertEquals(
            NotificationRuntimeBootstrapAction.Continue,
            decide(
                outcome = exhausted(),
                snapshot = idleSnapshot.copy(attemptedStartId = 12, latestStartId = 13),
            ).action,
        )
    }

    @Test
    fun terminalUserOwnedExhaustionStopsAndReconciles() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.StopAfterExhaustion,
                completedPushWakeGeneration = 3L,
                pendingUserOwnedStart = false,
                reconcileUserOwnedFailure = true,
            ),
            decide(
                outcome = exhausted(),
                snapshot =
                    idleSnapshot.copy(
                        pendingPushWakeGeneration = 3L,
                        completedPushWakeGeneration = 3L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    @Test
    fun priorSuccessPreventsLaterSystemWakeExhaustionFromDisablingThePreference() {
        val success =
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 1),
                snapshot = idleSnapshot.copy(pendingUserOwnedStart = true),
            )

        val laterExhaustion =
            decide(
                outcome = exhausted(),
                snapshot = idleSnapshot.copy(pendingUserOwnedStart = success.pendingUserOwnedStart),
            )

        assertEquals(false, laterExhaustion.reconcileUserOwnedFailure)
    }

    @Test
    fun successfulRuntimeKeepsGoingWhenNativePushSyncWasQueued() {
        assertEquals(
            NotificationRuntimeBootstrapAction.Continue,
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 1),
                snapshot = idleSnapshot.copy(pendingNativePushRegistrationSync = true),
            ).action,
        )
    }

    @Test
    fun destructiveRecoveryBoundaryAlwaysFinishesWithoutReconciliation() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 2L,
                pendingUserOwnedStart = false,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = 1),
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 20,
                        latestStartId = 21,
                        pendingPushWakeGeneration = 3L,
                        completedPushWakeGeneration = 2L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    private suspend fun runLoopScenario(
        onRoundStart: (round: Int, state: LoopState) -> Unit,
        attemptBehavior: (round: Int, trigger: ForegroundStartTrigger, attempt: Int) -> Unit,
    ): LoopResult {
        val pushSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        val runtimeSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}
        val state = LoopState()
        val recorder = LoopRecorder()
        var action = NotificationRuntimeBootstrapAction.Continue
        var round = 0
        while (action == NotificationRuntimeBootstrapAction.Continue) {
            round += 1
            require(round <= 6) { "bootstrap loop failed to terminate" }
            action =
                runBootstrapRound(
                    round = round,
                    state = state,
                    recorder = recorder,
                    pushSupervisor = pushSupervisor,
                    runtimeSupervisor = runtimeSupervisor,
                    onRoundStart = onRoundStart,
                    attemptBehavior = attemptBehavior,
                )
        }
        if (action == NotificationRuntimeBootstrapAction.Finish &&
            shouldStopAfterOneShotForegroundStart(true, state.backgroundConnectionEnabled)
        ) {
            recorder.connectionReleased = true
        }
        return recorder.toResult(action, state)
    }

    private suspend fun runBootstrapRound(
        round: Int,
        state: LoopState,
        recorder: LoopRecorder,
        pushSupervisor: NotificationRuntimeSupervisor,
        runtimeSupervisor: NotificationRuntimeSupervisor,
        onRoundStart: (round: Int, state: LoopState) -> Unit,
        attemptBehavior: (round: Int, trigger: ForegroundStartTrigger, attempt: Int) -> Unit,
    ): NotificationRuntimeBootstrapAction {
        val attemptStartId = state.latestStartId
        val pushWakeGeneration = state.pendingPushWakeGeneration
        val pushWakePending = pushWakeGeneration > state.completedPushWakeGeneration
        val trigger =
            attemptTriggerForBootstrapRound(
                pushWakePending = pushWakePending,
                pendingUserOwnedStart = state.pendingUserOwnedStart,
                initialTrigger = ForegroundStartTrigger.PushWake,
            )
        recorder.roundTriggers += trigger
        onRoundStart(round, state)
        var attempts = 0
        val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
        val outcome =
            supervisor.supervise(
                recoveryAllowed = { true },
                startRuntime = {
                    attempts += 1
                    attemptBehavior(round, trigger, attempts)
                    state.pendingNativePushRegistrationSync = false
                },
            )
        recorder.roundAttempts += attempts
        val decision =
            decideNotificationRuntimeBootstrap(
                outcome = outcome,
                snapshot = state.snapshot(attemptStartId, pushWakeGeneration.takeIf { pushWakePending }),
            )
        applyLoopDecision(state, recorder, outcome, decision)
        return decision.action
    }

    private fun applyLoopDecision(
        state: LoopState,
        recorder: LoopRecorder,
        outcome: NotificationRuntimeSupervisionOutcome,
        decision: NotificationRuntimeBootstrapDecision,
    ) {
        state.completedPushWakeGeneration = decision.completedPushWakeGeneration
        state.pendingUserOwnedStart = decision.pendingUserOwnedStart
        if (decision.recordPendingPushWakeCatchUp) recorder.catchUpSchedules += 1
        when (outcome) {
            is NotificationRuntimeSupervisionOutcome.Started -> {
                recorder.fallbackStarted += state.capabilityFallbackRequests.onRuntimeStarted()
            }
            is NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged -> {
                recorder.unavailableNotified = true
                recorder.fallbackUnavailable += state.capabilityFallbackRequests.onRuntimeUnavailable()
            }
            is NotificationRuntimeSupervisionOutcome.Exhausted -> {
                if (decision.action != NotificationRuntimeBootstrapAction.Continue) {
                    recorder.unavailableNotified = true
                    recorder.fallbackUnavailable += state.capabilityFallbackRequests.onRuntimeUnavailable()
                    if (decision.reconcileUserOwnedFailure) recorder.userOwnedFailureReconciled = true
                    recorder.connectionReleased = true
                }
            }
        }
    }

    private class LoopState {
        var latestStartId = 1
        var pendingPushWakeGeneration = 1L
        var completedPushWakeGeneration = 0L
        var pendingUserOwnedStart = false
        var pendingNativePushRegistrationSync = false
        var backgroundConnectionEnabled = false
        val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        fun snapshot(
            attemptedStartId: Int,
            attemptedPushWakeGeneration: Long?,
        ): NotificationRuntimeBootstrapSnapshot =
            NotificationRuntimeBootstrapSnapshot(
                attemptedStartId = attemptedStartId,
                latestStartId = latestStartId,
                attemptedPushWakeGeneration = attemptedPushWakeGeneration,
                pendingPushWakeGeneration = pendingPushWakeGeneration,
                completedPushWakeGeneration = completedPushWakeGeneration,
                pendingNativePushRegistrationSync = pendingNativePushRegistrationSync,
                pendingUserOwnedStart = pendingUserOwnedStart,
                backgroundConnectionEnabled = backgroundConnectionEnabled,
                pendingCapabilityFallback = capabilityFallbackRequests.hasPendingRequest,
            )
    }

    private class LoopRecorder {
        val roundTriggers = mutableListOf<ForegroundStartTrigger>()
        val roundAttempts = mutableListOf<Int>()
        val fallbackStarted = mutableListOf<Long>()
        val fallbackUnavailable = mutableListOf<Long>()
        var catchUpSchedules = 0
        var unavailableNotified = false
        var userOwnedFailureReconciled = false
        var connectionReleased = false

        fun toResult(
            action: NotificationRuntimeBootstrapAction,
            state: LoopState,
        ): LoopResult =
            LoopResult(
                roundTriggers = roundTriggers,
                roundAttempts = roundAttempts,
                finalAction = action,
                completedPushWakeGeneration = state.completedPushWakeGeneration,
                pendingUserOwnedStart = state.pendingUserOwnedStart,
                pendingNativePushRegistrationSync = state.pendingNativePushRegistrationSync,
                catchUpSchedules = catchUpSchedules,
                fallbackStarted = fallbackStarted,
                fallbackUnavailable = fallbackUnavailable,
                unavailableNotified = unavailableNotified,
                userOwnedFailureReconciled = userOwnedFailureReconciled,
                connectionReleased = connectionReleased,
            )
    }

    private data class LoopResult(
        val roundTriggers: List<ForegroundStartTrigger>,
        val roundAttempts: List<Int>,
        val finalAction: NotificationRuntimeBootstrapAction,
        val completedPushWakeGeneration: Long,
        val pendingUserOwnedStart: Boolean,
        val pendingNativePushRegistrationSync: Boolean,
        val catchUpSchedules: Int,
        val fallbackStarted: List<Long>,
        val fallbackUnavailable: List<Long>,
        val unavailableNotified: Boolean,
        val userOwnedFailureReconciled: Boolean,
        val connectionReleased: Boolean,
    )

    private fun decide(
        outcome: NotificationRuntimeSupervisionOutcome,
        snapshot: NotificationRuntimeBootstrapSnapshot = idleSnapshot,
    ): NotificationRuntimeBootstrapDecision =
        decideNotificationRuntimeBootstrap(
            outcome = outcome,
            snapshot = snapshot,
        )

    private fun exhausted(attempts: Int = 4) =
        NotificationRuntimeSupervisionOutcome.Exhausted(
            attempts = attempts,
            failureClass = "RelayFailure",
        )

    private companion object {
        val idleSnapshot =
            NotificationRuntimeBootstrapSnapshot(
                attemptedStartId = 10,
                latestStartId = 10,
                attemptedPushWakeGeneration = null,
                pendingPushWakeGeneration = 0L,
                completedPushWakeGeneration = 0L,
                pendingNativePushRegistrationSync = false,
                pendingUserOwnedStart = false,
            )
    }
}
