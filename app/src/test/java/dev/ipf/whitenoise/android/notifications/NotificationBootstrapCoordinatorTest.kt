package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
            assertEquals(listOf(false), host.stalledReports)
        }

    /** A wanted connection keeps its service after four failed attempts and recovers in a later round (#6352). */
    @Test
    fun exhaustedKeptConnectionRetriesLaterWithoutReleasingTheService() =
        runTest {
            listOf(ForegroundStartTrigger.UserToggle, ForegroundStartTrigger.SystemWake).forEach { start ->
                val begun = testScheduler.currentTime
                val host =
                    runCoordinatorScenario(
                        initialTrigger = start,
                        initialPushWakeGeneration = 0L,
                        stopWhenFinished = false,
                        setup = {
                            it.backgroundConnectionEnabled = true
                            it.pendingUserOwnedStart = start == ForegroundStartTrigger.UserToggle
                        },
                        onRoundStart = { _, _ -> },
                        attemptBehavior = { round, _, _ -> round == 4 || error("runtime cannot start") },
                    )

                assertEquals(listOf(4, 4, 4, 1), host.roundAttempts)
                assertEquals("waits 1, 2 and 4 minutes", 7 * 60_000L, testScheduler.currentTime - begun)
                assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
                assertEquals(listOf(true, true, true, false), host.stalledReports)
                assertTrue("the running service must stay", host.releasedStartIds.isEmpty())
            }
        }

    /** The receiver also reconnects without this loop. Its return clears the warning at once, not at the timer. */
    @Test
    fun aReceiverThatRecoversByItselfClearsTheWarning() =
        runTest {
            lateinit var waiting: FakeBootstrapHost
            backgroundScope.launch {
                delay(5_000L)
                waiting.receiverActive.value = true
            }
            val host =
                runCoordinatorScenario(
                    initialTrigger = ForegroundStartTrigger.UserToggle,
                    initialPushWakeGeneration = 0L,
                    stopWhenFinished = false,
                    setup = {
                        waiting = it
                        it.backgroundConnectionEnabled = true
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { _, _, _ -> waiting.receiverActive.value || error("runtime cannot start") },
                )

            assertEquals(5_000L, testScheduler.currentTime)
            assertEquals(listOf(true, false), host.stalledReports)
        }

    /** A round that fails with the receiver up waits for its timer, because nothing new has happened. */
    @Test
    fun aReceiverThatWasUpWhenTheRoundFailedDoesNotEndTheWait() =
        runTest {
            runCoordinatorScenario(
                initialTrigger = ForegroundStartTrigger.UserToggle,
                initialPushWakeGeneration = 0L,
                stopWhenFinished = false,
                setup = {
                    it.receiverActive.value = true
                    it.backgroundConnectionEnabled = true
                },
                onRoundStart = { _, _ -> },
                attemptBehavior = { round, _, _ -> round == 2 || error("accounts cannot be read") },
            )

            assertEquals(60_000L, testScheduler.currentTime)
        }

    /** A start that arrives during the wait, such as opening the app, runs the next round at once (#6352). */
    @Test
    fun aNewStartEndsTheWaitForTheNextRound() =
        runTest {
            lateinit var waiting: FakeBootstrapHost
            backgroundScope.launch {
                delay(5_000L)
                waiting.deliverStart()
            }
            val host =
                runCoordinatorScenario(
                    initialTrigger = ForegroundStartTrigger.UserToggle,
                    initialPushWakeGeneration = 0L,
                    stopWhenFinished = false,
                    setup = {
                        waiting = it
                        it.backgroundConnectionEnabled = true
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { round, _, _ -> round == 2 || error("runtime cannot start") },
                )

            assertEquals(listOf(4, 1), host.roundAttempts)
            assertEquals(5_000L, testScheduler.currentTime)
        }

    /** The wait between rounds doubles from one minute and never exceeds 15 minutes. */
    @Test
    fun slowRetryWaitsGrowToAFixedMaximum() {
        val minutes = connectionSlowRetryDelays().take(7).map { it / 60_000L }.toList()

        assertEquals(listOf(1L, 2L, 4L, 8L, 15L, 15L, 15L), minutes)
    }

    /** Without Keep Connected, a round that uses up its attempts still ends and releases the service. */
    @Test
    fun exhaustedRoundStopsWhenTheConnectionIsNotWanted() =
        runTest {
            val host =
                runCoordinatorScenario(
                    onRoundStart = { round, state ->
                        if (round == 1) {
                            state.latestStartId = 2
                            state.pendingUserOwnedStart = true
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
            assertTrue(host.stalledReports.isEmpty())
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
            assertTrue(exhaustedFallback.stalledReports.isEmpty())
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
            assertTrue(host.stalledReports.isEmpty())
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

    /** A start that arrives while the coordinator reads whether Keep connected may run gets its own round (#6381). */
    @Test
    fun aStartArrivingDuringTheKeepConnectedReadIsNeverLeftBehind() =
        runTest {
            for (arrivingRead in 1..3) {
                val host =
                    runCoordinatorScenario(
                        setup = { state ->
                            state.onKeepConnectedRead = { read -> if (read == arrivingRead) state.deliverStart() }
                        },
                        onRoundStart = { _, _ -> },
                        attemptBehavior = { _, _, _ -> true },
                    )
                val rounds = if (host.latestStartId > 1) 2 else 1
                assertEquals("start during read $arrivingRead", rounds, host.roundTriggers.size)
                assertEquals("start during read $arrivingRead", listOf(host.latestStartId), host.releasedStartIds)
            }
        }

    /**
     * A wipe that changes the recovery boundary ends the round, and a start that arrives while the coordinator then
     * reads whether Keep connected may run gets its own round. The wipe still running ends that round before any
     * runtime start, and the release names the newest start, which is the only one the service accepts (#6381).
     */
    @Test
    fun aStartArrivingAfterAWipeEndedTheRoundGetsItsOwnRound() =
        runTest {
            lateinit var wiping: FakeBootstrapHost
            val host =
                runCoordinatorScenario(
                    setup = { state ->
                        wiping = state
                        state.onKeepConnectedRead = { read -> if (read == 1) state.deliverStart() }
                    },
                    onRoundStart = { _, _ -> },
                    attemptBehavior = { _, _, _ ->
                        wiping.recoveryAllowed = false
                        error("wipe started")
                    },
                )

            assertEquals("the newer start gets a round of its own", 2, host.roundTriggers.size)
            assertEquals("no runtime start while the wipe runs", listOf(1, 0), host.roundAttempts)
            assertEquals(listOf(host.latestStartId), host.releasedStartIds)
            assertEquals(NotificationRuntimeBootstrapAction.Finish, host.finalAction)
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
        var backgroundConnectionEnabled = false

        /** False once a wipe or sign-out changed the recovery boundary, which ends a round before its next attempt. */
        var recoveryAllowed = true
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        private var keepConnectedReads = 0

        /** Runs while the coordinator reads whether Keep connected may run, with that read's number. */
        var onKeepConnectedRead: (read: Int) -> Unit = {}

        /** Notifications count as allowed here, so [backgroundConnectionEnabled] alone answers. */
        override suspend fun keepConnectedMayRun(): Boolean {
            keepConnectedReads += 1
            onKeepConnectedRead(keepConnectedReads)
            return backgroundConnectionEnabled
        }

        override suspend fun durablePushSyncPending() = onDurableSyncCheck?.invoke() ?: durableNativePushSyncPending

        val roundTriggers = mutableListOf<ForegroundStartTrigger>()
        val roundAttempts = mutableListOf<Int>()
        val fallbackStarted = mutableListOf<Long>()
        val fallbackUnavailable = mutableListOf<Long>()
        val releasedStartIds = mutableListOf<Int>()
        val diagnostics = mutableListOf<Pair<NotificationBootstrapDiagnostic, Int>>()
        var catchUpSchedules = 0
        var unavailableCalls = 0
        val stalledReports = mutableListOf<Boolean>()
        val receiverActive = MutableStateFlow(false)
        private val nextStart = Channel<Unit>(Channel.CONFLATED)
        private val nextRound = NextConnectionRound(nextStart, receiverActive)
        lateinit var finalAction: NotificationRuntimeBootstrapAction

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            round += 1
            require(round <= 6) { "bootstrap coordinator failed to terminate" }
            roundTriggers += trigger
            nextRound.onRoundStarted()
            onRoundStart(round, this)
            var attempts = 0
            val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
            val outcome =
                supervisor.superviseAttempt(
                    recoveryAllowed = { recoveryAllowed },
                    startRuntime = {
                        attempts += 1
                        val started = attemptBehavior(round, trigger, attempts)
                        if (started) pendingNativePushRegistrationSync = false
                        started
                    },
                )
            roundAttempts += attempts
            nextRound.onRoundEnded()
            return outcome
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) {
            fallbackStarted += generations
        }

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
            unavailableCalls += 1
            fallbackUnavailable += generations
        }

        /** Records each report, so a test can check when the connection counts as stalled. */
        override fun onConnectionStalled(stalled: Boolean) {
            stalledReports += stalled
        }

        /** Waits as the service does, for a start command or a receiver that came up. */
        override suspend fun awaitNextStart() = nextRound.await()

        /** Delivers another start command, as the service does. */
        fun deliverStart() {
            latestStartId += 1
            nextStart.trySend(Unit)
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
