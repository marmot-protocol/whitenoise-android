package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertEquals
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

    /** A solitary push-wake failure finishes cleanly while scheduling durable catch-up. */
    @Test
    fun pushWakeExhaustionFinishesCleanlyWhenNoOtherWorkIsQueued() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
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

    /** An in-flight Keep Connected toggle forces a follow-up round after push-wake exhaustion. */
    @Test
    fun pushWakeExhaustionContinuesForInFlightUserToggleKeepConnected() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = true,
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

    /** A capability fallback joined on Main with the same start ID still receives a follow-up round. */
    @Test
    fun pushWakeExhaustionContinuesForCapabilityFallbackJoinedOnSameStartId() {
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

    /** Already-enabled Keep Connected continues into a non-push startup round after push exhaustion. */
    @Test
    fun pushWakeExhaustionContinuesWhenBackgroundConnectionIsEnabled() {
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

    /** A pending native-push registration sync continues even when queued before the push wake. */
    @Test
    fun pushWakeExhaustionContinuesForPendingNativePushRegistrationSync() {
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

    /** A backoff-deferred push wake advances its generation and keeps queued non-push work alive. */
    @Test
    fun deferredPushWakeContinuesForQueuedWorkAndFinishesWhenSolitary() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Continue,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = true,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Deferred,
                snapshot =
                    idleSnapshot.copy(
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                        pendingUserOwnedStart = true,
                        backgroundConnectionEnabled = true,
                    ),
            ),
        )
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 6L,
                pendingUserOwnedStart = false,
                recordPendingPushWakeCatchUp = true,
            ),
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Deferred,
                snapshot =
                    idleSnapshot.copy(
                        attemptedPushWakeGeneration = 6L,
                        pendingPushWakeGeneration = 6L,
                        completedPushWakeGeneration = 5L,
                    ),
            ),
        )
    }

    /** Pre-wrap push-wake exhaustion never consumes a wrapped post-wrap generation. */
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

    /** Once no push wake is pending, follow-up rounds leave the 1-attempt PushWake lane. */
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
    fun exhaustionDoesNotConsumeANewerServiceStartId() {
        assertEquals(
            NotificationRuntimeBootstrapAction.Continue,
            decide(
                outcome = exhausted(),
                snapshot = idleSnapshot.copy(attemptedStartId = 12, latestStartId = 13),
            ).action,
        )
    }

    /** A start the user asked for stops once its attempts are used up and the connection is no longer wanted. */
    @Test
    fun terminalUserOwnedExhaustionStopsWhenTheConnectionIsNotWanted() {
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.StopAfterExhaustion,
                completedPushWakeGeneration = 3L,
                pendingUserOwnedStart = false,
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

    /** A connection that ran before keeps being retried when a later start uses up its attempts. */
    @Test
    fun exhaustionAfterAnEarlierSuccessRetriesTheWantedConnection() {
        val success =
            decide(
                outcome = NotificationRuntimeSupervisionOutcome.Started(attempts = 1),
                snapshot = idleSnapshot.copy(pendingUserOwnedStart = true),
            )
        val wanted = idleSnapshot.copy(backgroundConnectionEnabled = true)

        val laterExhaustion =
            decide(
                outcome = exhausted(),
                snapshot = wanted.copy(pendingUserOwnedStart = success.pendingUserOwnedStart),
            )

        assertEquals(NotificationRuntimeBootstrapAction.RetryLater, laterExhaustion.action)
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

    /** Removing an account ends a one-shot start, but a wanted connection keeps trying for the accounts left. */
    @Test
    fun destructiveRecoveryBoundaryEndsOnlyAConnectionNobodyKeeps() {
        val boundary = NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = 1)
        val kept = decide(outcome = boundary, snapshot = idleSnapshot.copy(backgroundConnectionEnabled = true))
        assertEquals(NotificationRuntimeBootstrapAction.RetryLater, kept.action)
        assertEquals(
            NotificationRuntimeBootstrapDecision(
                action = NotificationRuntimeBootstrapAction.Finish,
                completedPushWakeGeneration = 2L,
                pendingUserOwnedStart = false,
            ),
            decide(
                outcome = boundary,
                snapshot =
                    idleSnapshot.copy(
                        attemptedStartId = 20,
                        latestStartId = 20,
                        pendingPushWakeGeneration = 3L,
                        completedPushWakeGeneration = 2L,
                        pendingUserOwnedStart = true,
                    ),
            ),
        )
    }

    /** A start that came after the boundary changed gets a round of its own and stays user-owned if it was (#6381). */
    @Test
    fun aStartAfterTheRecoveryBoundaryChangedGetsItsOwnRound() {
        val boundary = NotificationRuntimeSupervisionOutcome.RecoveryBoundaryChanged(attempts = 1)
        for (kept in listOf(false, true)) {
            assertEquals(
                "Keep connected may run: $kept",
                NotificationRuntimeBootstrapDecision(
                    action = NotificationRuntimeBootstrapAction.Continue,
                    completedPushWakeGeneration = 2L,
                    pendingUserOwnedStart = true,
                ),
                decide(
                    outcome = boundary,
                    snapshot =
                        idleSnapshot.copy(
                            attemptedStartId = 20,
                            latestStartId = 21,
                            completedPushWakeGeneration = 2L,
                            pendingUserOwnedStart = true,
                            backgroundConnectionEnabled = kept,
                        ),
                ),
            )
        }
    }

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
