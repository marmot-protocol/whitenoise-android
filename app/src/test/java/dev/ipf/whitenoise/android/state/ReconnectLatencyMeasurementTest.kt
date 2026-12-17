package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppPerformanceOperationSnapshotFfi
import dev.ipf.marmotkit.DurationHistogramSnapshotFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.nativePerformanceFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit contracts for monotonic reconnect latency measurement, native stage deltas, and banner timing (#5281). */
class ReconnectLatencyMeasurementTest {
    @Test
    fun bannerTimingRecorderTracksOnlyClosedBannerTransitionsAndDeduplicatesRepeats() {
        var now = 1_000L
        val recorder = ConnectivityBannerTimingRecorder(nowMillis = { now })
        recorder.record(PerformancePhase.ACCOUNT_CATCH_UP_RETURNED)
        recorder.record(PerformancePhase.CONNECTION_BANNER_OFFLINE)
        now += 200L
        recorder.record(PerformancePhase.CONNECTION_BANNER_OFFLINE)
        now += 300L
        recorder.record(PerformancePhase.CONNECTION_BANNER_CONNECTING)
        now += 200L
        recorder.record(PerformancePhase.CONNECTION_BANNER_CATCHING_UP)
        now += 200L
        recorder.record(PerformancePhase.CONNECTION_BANNER_CONNECTED)
        now += 800L
        recorder.record(PerformancePhase.CONNECTION_BANNER_HIDDEN, connectedFlashCompleted = true)

        assertEquals(
            listOf(
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_OFFLINE, 1_000L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTING, 1_500L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CATCHING_UP, 1_700L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 1_900L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    2_700L,
                    connectedFlashCompleted = true,
                ),
            ),
            recorder.samples(),
        )
    }

    @Test
    fun evaluateBannerRecoveryTimingIgnoresStaleTransitionsAndDetectsHiddenBeforeTarget() {
        val samples =
            listOf(
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 900L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    950L,
                    connectedFlashCompleted = true,
                ),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTING, 1_050L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 1_400L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    2_200L,
                    connectedFlashCompleted = true,
                ),
            )
        val outcome = evaluateBannerRecoveryTiming(settledRouteAtMillis = 1_000L, samples = samples)
        assertTrue(outcome is BannerRecoveryTimingOutcome.Valid)
        val timing = (outcome as BannerRecoveryTimingOutcome.Valid).timing
        assertEquals(1_400L, timing.connectedAtMillis)
        assertEquals(2_200L, timing.hiddenAfterConnectedAtMillis)
        assertEquals(400L, timing.connectedDelayMillis)
        assertEquals(800L, timing.connectedDisplayMillis)
        assertTrue(timing.acknowledgedAndHiddenBefore(targetAtMillis = 2_500L))
        assertFalse(timing.acknowledgedAndHiddenBefore(targetAtMillis = 2_000L))
    }

    @Test
    fun evaluateBannerRecoveryTimingRejectsInvertedBannerTimestamps() {
        val samples =
            listOf(
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 2_000L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    1_900L,
                    connectedFlashCompleted = true,
                ),
            )
        val outcome = evaluateBannerRecoveryTiming(settledRouteAtMillis = 1_000L, samples = samples)
        assertTrue("Expected invalid interval, got $outcome", outcome is BannerRecoveryTimingOutcome.Invalid)
    }

    @Test
    fun evaluateBannerRecoveryTimingRejectsInterruptedConnectedFlash() {
        val samples =
            listOf(
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 1_400L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_OFFLINE, 1_600L),
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 2_000L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    2_800L,
                    connectedFlashCompleted = true,
                ),
            )
        val outcome = evaluateBannerRecoveryTiming(settledRouteAtMillis = 1_000L, samples = samples)
        assertTrue(
            "Interrupted Connected flash must fail, got $outcome",
            outcome is BannerRecoveryTimingOutcome.Invalid,
        )

        val catchingUpInterruption =
            evaluateBannerRecoveryTiming(
                settledRouteAtMillis = 1_000L,
                samples =
                    listOf(
                        ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 1_400L),
                        ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CATCHING_UP, 1_550L),
                    ),
            )
        assertTrue(
            "CatchingUp interrupting Connected must fail, got $catchingUpInterruption",
            catchingUpInterruption is BannerRecoveryTimingOutcome.Invalid,
        )
    }

    @Test
    fun evaluateBannerRecoveryTimingRejectsEarlyResetToHiddenBeforeFlashCompletes() {
        val samples =
            listOf(
                ConnectivityBannerTimingSample(PerformancePhase.CONNECTION_BANNER_CONNECTED, 1_400L),
                ConnectivityBannerTimingSample(
                    PerformancePhase.CONNECTION_BANNER_HIDDEN,
                    1_550L,
                    connectedFlashCompleted = false,
                ),
            )
        val outcome = evaluateBannerRecoveryTiming(settledRouteAtMillis = 1_000L, samples = samples)
        assertTrue(
            "Reset to Hidden before flash timer completes must not count as acknowledgement, got $outcome",
            outcome is BannerRecoveryTimingOutcome.Invalid,
        )
    }

    @Test
    fun nativeReconnectStageDeltasLeaveUnobservedAndRegressedStagesUnknown() {
        val zero = operation(attempts = 0L, successes = 0L, failures = 0L, durationMs = 0L)
        val before =
            nativePerformanceFixture(zero).copy(
                accountTransportActivation = operation(1, 1, 0, 120),
                accountCatchUp = operation(2, 2, 0, 300),
                inboundDeliveryProjection = operation(5, 5, 0, 50),
            )
        val after =
            nativePerformanceFixture(zero).copy(
                accountTransportActivation = operation(2, 2, 0, 260),
                accountSubscriptionRegistration = zero,
                accountCatchUp = operation(3, 3, 0, 480),
                accountSync = zero,
                inboundDeliveryProjection = operation(3, 3, 0, 30),
            )

        val deltas = nativeReconnectStageDeltas(before, after)
        assertEquals(
            NativeReconnectStageDelta(attempts = 1, successes = 1, failures = 0, durationSumMillis = 140),
            deltas[NativeReconnectStage.TRANSPORT_ACTIVATION],
        )
        assertNull(deltas[NativeReconnectStage.SUBSCRIPTION_REGISTRATION])
        assertEquals(
            NativeReconnectStageDelta(attempts = 1, successes = 1, failures = 0, durationSumMillis = 180),
            deltas[NativeReconnectStage.ACCOUNT_CATCH_UP],
        )
        assertNull(deltas[NativeReconnectStage.ACCOUNT_SYNC])
        assertNull("Counter regression must stay unknown", deltas[NativeReconnectStage.INBOUND_DELIVERY_PROJECTION])
    }

    @Test
    fun observedPhaseIntervalRejectsNegativeIntervalsAndLeavesMissingPhasesUnknown() {
        val samples =
            listOf(
                sample(5L, PerformancePhase.ACCOUNT_CATCH_UP_RETURNED, elapsed = 800L, at = 5_800L),
                sample(5L, PerformancePhase.TIMELINE_PROJECTION_PUBLISHED, elapsed = 400L, at = 5_400L),
                sample(6L, PerformancePhase.ACCOUNT_CATCH_UP_RETURNED, elapsed = 500L, at = 6_500L),
                sample(6L, PerformancePhase.TIMELINE_PROJECTION_PUBLISHED, elapsed = 750L, at = 6_750L),
            )
        val negative =
            observedPhaseIntervalMillis(
                samples = samples,
                generation = 5L,
                startPhase = PerformancePhase.ACCOUNT_CATCH_UP_RETURNED,
                endPhase = PerformancePhase.TIMELINE_PROJECTION_PUBLISHED,
            )
        assertTrue("Inverted projection must fail rather than pass <= budget", negative is PhaseIntervalOutcome.Invalid)

        val unknown =
            observedPhaseIntervalMillis(
                samples = samples,
                generation = 6L,
                startPhase = PerformancePhase.CURRENT_REPLAY_COMPLETE,
                endPhase = PerformancePhase.TIMELINE_PROJECTION_PUBLISHED,
            )
        assertEquals(PhaseIntervalOutcome.Unknown, unknown)

        val valid =
            observedPhaseIntervalMillis(
                samples = samples,
                generation = 6L,
                startPhase = PerformancePhase.ACCOUNT_CATCH_UP_RETURNED,
                endPhase = PerformancePhase.TIMELINE_PROJECTION_PUBLISHED,
            )
        assertEquals(PhaseIntervalOutcome.Measured(250L), valid)
    }

    @Test
    fun heldPostReconnectTargetSeparatesRelayHoldFromIngestAndRenderAndIgnoresControlChatTraffic() {
        val origin =
            ReconnectTargetOrigin.PostReconnectHeld(
                settledRouteAtMillis = 10_000L,
                relayReconnectedAtMillis = 10_400L,
                fixtureSentAtMillis = 10_600L,
                fixtureReleasedAtMillis = 14_600L,
            )
        val outcome =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(8L, 7L),
                    durableObservations =
                        listOf(
                            TargetObservation(atMillis = 11_000L, matchesTarget = false, count = 1),
                            TargetObservation(atMillis = 14_850L, matchesTarget = true, count = 1),
                        ),
                    chatListObservations =
                        listOf(
                            TargetObservation(atMillis = 11_050L, matchesTarget = false, count = 1),
                            TargetObservation(atMillis = 15_000L, matchesTarget = true, count = 1),
                        ),
                    conversationObservations =
                        listOf(
                            TargetObservation(atMillis = 11_100L, matchesTarget = false, count = 1),
                            TargetObservation(atMillis = 15_100L, matchesTarget = true, count = 1),
                        ),
                    ceilingMillis = 5_000L,
                ),
            )
        assertEquals(
            ReconnectTargetOutcome.Completed(
                ReconnectTargetLatency(
                    relayHoldMillis = 4_000L,
                    durableLatencyMillis = 250L,
                    chatListLatencyMillis = 400L,
                    conversationLatencyMillis = 500L,
                    ingestToChatListMillis = 150L,
                    ingestToConversationMillis = 250L,
                ),
            ),
            outcome,
        )
    }

    @Test
    fun evaluateReconnectTargetRejectsControlOnlyTrafficDuplicatesAndInvertedCausalOrder() {
        val origin =
            ReconnectTargetOrigin.PostReconnectHealthy(
                settledRouteAtMillis = 10_000L,
                relayReconnectedAtMillis = 10_200L,
                fixtureSentAtMillis = 10_300L,
            )
        val controlOnly =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(8L, 7L),
                    durableObservations = listOf(TargetObservation(10_500L, matchesTarget = false, count = 1)),
                    chatListObservations = listOf(TargetObservation(10_550L, matchesTarget = false, count = 1)),
                    conversationObservations = listOf(TargetObservation(10_600L, matchesTarget = false, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(controlOnly is ReconnectTargetOutcome.Failed)

        val duplicateAfterMatch =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(8L, 7L),
                    durableObservations =
                        listOf(
                            TargetObservation(10_400L, matchesTarget = true, count = 1),
                            TargetObservation(10_450L, matchesTarget = true, count = 2),
                        ),
                    chatListObservations = listOf(TargetObservation(10_460L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(10_470L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue("Duplicate count after exact match must fail", duplicateAfterMatch is ReconnectTargetOutcome.Failed)

        val staleCycle =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(7L, 7L),
                    durableObservations = listOf(TargetObservation(10_400L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(10_450L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(10_500L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(staleCycle is ReconnectTargetOutcome.Failed)
    }

    @Test
    fun evaluateReconnectTargetRejectsDurableObservationOverCeiling() {
        val origin =
            ReconnectTargetOrigin.PostReconnectHealthy(
                settledRouteAtMillis = 10_000L,
                relayReconnectedAtMillis = 10_200L,
                fixtureSentAtMillis = 10_300L,
            )
        val durableOverCeiling =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(8L, 7L),
                    durableObservations = listOf(TargetObservation(15_500L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(10_450L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(10_500L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(
            "Durable observation over ceiling must fail even when UI observations fit budget",
            durableOverCeiling is ReconnectTargetOutcome.Failed,
        )
    }

    @Test
    fun evaluateReconnectTargetLeavesPollInterleavedIngestToRenderUnknown() {
        val origin =
            ReconnectTargetOrigin.PostReconnectHealthy(
                settledRouteAtMillis = 10_000L,
                relayReconnectedAtMillis = 10_200L,
                fixtureSentAtMillis = 10_300L,
            )
        val pollInterleavedUiBeforeDurable =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(8L, 7L),
                    durableObservations = listOf(TargetObservation(10_900L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(10_700L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(11_000L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertEquals(
            ReconnectTargetOutcome.Completed(
                ReconnectTargetLatency(
                    relayHoldMillis = null,
                    durableLatencyMillis = 600L,
                    chatListLatencyMillis = 400L,
                    conversationLatencyMillis = 700L,
                    ingestToChatListMillis = null,
                    ingestToConversationMillis = 100L,
                ),
            ),
            pollInterleavedUiBeforeDurable,
        )
    }

    @Test
    fun postBannerHiddenOriginEnforcesCausalMilestones() {
        val validBannerHidden =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin =
                        ReconnectTargetOrigin.PostBannerHidden(
                            settledRouteAtMillis = 10_000L,
                            bannerConnectedAtMillis = 10_300L,
                            bannerHiddenAtMillis = 11_100L,
                            fixtureSentAtMillis = 11_200L,
                        ),
                    provenance = ReconnectCycleProvenance.RecoveryGeneration(3L, 2L),
                    durableObservations = listOf(TargetObservation(11_400L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(11_500L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(11_600L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(validBannerHidden is ReconnectTargetOutcome.Completed)
    }

    @Test
    fun routeHandoffOriginAndProvenanceEnforceCausalMilestones() {
        val invalidHandoff =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin =
                        ReconnectTargetOrigin.RouteHandoff(
                            originalTransportCutAtMillis = 20_000L,
                            relayReconnectedAtMillis = 19_900L,
                            fixtureSentAtMillis = 20_100L,
                        ),
                    provenance =
                        ReconnectCycleProvenance.RouteHandoffReconnect(
                            observedConnections = 4,
                            baselineConnections = 2,
                            replacementRouteValidated = true,
                        ),
                    durableObservations = listOf(TargetObservation(20_300L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(20_350L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(20_400L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(invalidHandoff is ReconnectTargetOutcome.Failed)

        val unattributedHandoff =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin =
                        ReconnectTargetOrigin.RouteHandoff(
                            originalTransportCutAtMillis = 20_000L,
                            relayReconnectedAtMillis = 20_050L,
                            fixtureSentAtMillis = 20_100L,
                        ),
                    provenance =
                        ReconnectCycleProvenance.RouteHandoffReconnect(
                            observedConnections = 2,
                            baselineConnections = 2,
                            replacementRouteValidated = true,
                        ),
                    durableObservations = listOf(TargetObservation(20_300L, matchesTarget = true, count = 1)),
                    chatListObservations = listOf(TargetObservation(20_350L, matchesTarget = true, count = 1)),
                    conversationObservations = listOf(TargetObservation(20_400L, matchesTarget = true, count = 1)),
                    ceilingMillis = 5_000L,
                ),
            )
        assertTrue(unattributedHandoff is ReconnectTargetOutcome.Failed)
    }

    private fun operation(
        attempts: Long,
        successes: Long,
        failures: Long,
        durationMs: Long,
    ): AppPerformanceOperationSnapshotFfi =
        AppPerformanceOperationSnapshotFfi(
            attempts = attempts.toULong(),
            successes = successes.toULong(),
            failures = failures.toULong(),
            durationMs =
                DurationHistogramSnapshotFfi(
                    buckets = emptyList(),
                    overflowCount = 0uL,
                    sumMs = durationMs.toULong(),
                ),
        )

    private fun sample(
        generation: Long,
        phase: PerformancePhase,
        elapsed: Long,
        at: Long,
    ): NotificationNetworkRecoverySample =
        NotificationNetworkRecoverySample(
            generation = generation,
            phase = phase,
            elapsedMillis = elapsed,
            result = PerformanceResult.SUCCESS,
            layer = PerformanceLayer.ANDROID,
            attempt = 1,
            count = 1,
            recordedAtMillis = at,
        )
}
