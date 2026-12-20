package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.chats.ConnectivityBannerTarget
import dev.ipf.whitenoise.android.ui.chats.connectivityBannerTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatListConnectionRecoveryTest {
    /** A zero-relay or unobserved-health drain returning Ok cannot mark transport ready before relays connect. */
    @Test
    fun zeroRelayAndUnobservedHealthDrainCannotPromoteAttemptToReady() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var signals =
                ConnectivitySignals(
                    hasActiveNetwork = true,
                    hasValidatedInternet = true,
                    relayHealthObserved = false,
                )
            var catchUpLaunches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { !signals.hasConfirmedNoInternet },
                    launchCatchUpRequest = {
                        catchUpLaunches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { signals.relaysConfirmedConnected },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, catchUpLaunches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)

                // Zero-relay startup pool still cannot settle Ready.
                signals = signals.copy(relayHealthObserved = true, relayTotalCount = 0, relayConnectedCount = 0)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(2, catchUpLaunches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)

                // Once a relay connects, onRelaysConnected runs a fresh connected catch-up and settles Ready.
                signals = signals.copy(relaysConnected = true, relayTotalCount = 2, relayConnectedCount = 1)
                owner.onRelaysConnected()
                runCurrent()
                assertEquals(3, catchUpLaunches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** A catch-up launched before relays connected re-runs once when relays finish connecting mid-flight. */
    @Test
    fun preConnectDrainReRunsOnceAfterRelaysConnectMidFlight() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = false
            val first = CompletableDeferred<AccountCatchUpResult>()
            val second = CompletableDeferred<AccountCatchUpResult>()
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        if (launches == 1) first else second
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                relaysConnected = true
                first.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(2, launches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                second.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** Connected catch-up failures drop to Connecting during retry backoff and return to Catching up on retry. */
    @Test
    fun connectedCatchUpFailureMarksBackoffPendingAndRetriesUntilSuccess() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val retryDeferred = CompletableDeferred<AccountCatchUpResult>()
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        if (launches == 1) {
                            CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Failed))
                        } else {
                            retryDeferred
                        }
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { true },
                    connectedRetryDelaysMs = listOf(1_000L, 2_000L),
                )
            val connectedSignals =
                ConnectivitySignals(
                    hasActiveNetwork = true,
                    hasValidatedInternet = true,
                    relaysConnected = true,
                    relayHealthObserved = true,
                    relayTotalCount = 2,
                    relayConnectedCount = 2,
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, launches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                assertTrue(owner.state.catchUpBackoffPending)
                assertEquals(
                    ConnectivityBannerTarget.Connecting,
                    connectivityBannerTarget(connectedSignals, "personal", 4, owner.state),
                )

                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(2, launches)
                assertFalse(owner.state.catchUpBackoffPending)
                assertEquals(
                    ConnectivityBannerTarget.Updating,
                    connectivityBannerTarget(connectedSignals, "personal", 4, owner.state),
                )

                retryDeferred.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** A relay-only outage from Ready moves back to Attempting so reconnect enters Catching up and runs catch-up. */
    @Test
    fun relayOnlyOutageFromReadyRunsConnectedCatchUpOnReconnect() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = true
            val reconnectCatchUp = CompletableDeferred<AccountCatchUpResult>()
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        if (launches == 1) {
                            CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                        } else {
                            reconnectCatchUp
                        }
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)

                // Relays drop while OS route stays up: session leaves Ready without launching a zero-relay drain.
                relaysConnected = false
                owner.onRelaysDisconnected()
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                assertEquals(1, launches)

                // Relays reconnect: connected catch-up starts immediately and settles only on completion.
                relaysConnected = true
                owner.onRelaysConnected()
                runCurrent()
                assertEquals(2, launches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                reconnectCatchUp.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** Silent Validating started while relay health is unobserved stays Validating when relays report connected. */
    @Test
    fun silentValidatingStaysSilentWhenRelaysReportConnected() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = false
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                )
            try {
                owner.beginSubscriptionValidation(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, launches)
                assertEquals(ChatListConnectionPhase.Validating, owner.state.phase)

                relaysConnected = true
                owner.onRelaysConnected()
                assertEquals(ChatListConnectionPhase.Validating, owner.state.phase)
                runCurrent()
                assertEquals(2, launches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** A relay drop mid-catch-up cancels the pre-outage drain so reconnect launches a fresh connected catch-up. */
    @Test
    fun relayDropMidConnectedCatchUpInvalidatesPreOutageDrainAndRelaunchesOnReconnect() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = true
            val first = CompletableDeferred<AccountCatchUpResult>()
            val second = CompletableDeferred<AccountCatchUpResult>()
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        if (launches == 1) first else second
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, launches)

                // Relays drop while first connected catch-up is in flight, then reconnect before first finishes.
                relaysConnected = false
                owner.onRelaysDisconnected()
                relaysConnected = true
                owner.onRelaysConnected()
                runCurrent()
                assertEquals(2, launches)

                // Late completion of the pre-outage drain cannot settle Ready; only the post-reconnect drain does.
                first.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                second.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** Reopening a live stream while already Ready on the same session restores Ready without another catch-up. */
    @Test
    fun liveStreamReopenRestoresReadyWithoutRepeatingFullCatchUp() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { true },
                    networkGeneration = { 9L },
                )
            try {
                val first = owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observeOrReconcileReopen(owner.launchCatchUp())
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
                assertEquals(1, launches)

                // Ordinary stream EOF/reopen while relays stay up restores Ready with no extra catch-up.
                owner.finishSessionAttempt(first)
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observeOrReconcileReopen(null)
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
                assertEquals(1, launches)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** Reopening a live stream when no connected catch-up succeeded yet runs a fresh connected catch-up. */
    @Test
    fun liveStreamReopenLaunchesFreshConnectedCatchUpWhenNotYetReady() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = false
            var freshLaunches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    launchFreshCatchUpRequest = {
                        freshLaunches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                )
            try {
                val first = owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observeOrReconcileReopen(owner.launchCatchUp())
                runCurrent()
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)

                relaysConnected = true
                owner.finishSessionAttempt(first)
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observeOrReconcileReopen(null)
                runCurrent()
                assertEquals(1, freshLaunches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** AccountCatchUpCoordinator releases running before completing waiters and queues fresh post-connect work. */
    @Test
    fun coordinatorReleasesRunningBeforeWaiterResumesAndNeverCoalescesPreConnectDrain() =
        runTest {
            val coordinator = AccountCatchUpCoordinator(this)
            val key = AccountCatchUpKey(accountRef = "personal", runtimeGeneration = 4, networkGeneration = 8L)
            val releaseFirst = CompletableDeferred<Boolean>()
            var startedCalls = 0
            val first =
                coordinator.launch(key) {
                    startedCalls += 1
                    releaseFirst.await()
                }
            runCurrent()
            assertEquals(1, startedCalls)

            // Launching after the captured start sequence must queue a successor instead of sharing first.
            val fresh =
                coordinator.launchAfter(coordinator.captureStartSequence(), key) {
                    startedCalls += 1
                    true
                }
            assertNotSame(first, fresh)
            releaseFirst.complete(true)
            runCurrent()
            assertEquals(AccountCatchUpOutcome.Succeeded, first.await().outcome)
            assertEquals(AccountCatchUpOutcome.Succeeded, fresh.await().outcome)
            assertEquals(2, startedCalls)

            // An immediate launch right after completion starts a brand-new call instead of reusing finished work.
            val third =
                coordinator.launch(key) {
                    startedCalls += 1
                    true
                }
            assertNotSame(fresh, third)
            runCurrent()
            assertEquals(AccountCatchUpOutcome.Succeeded, third.await().outcome)
            assertEquals(3, startedCalls)
        }

    /** Connected catch-up retry stops when backgrounded or locked and caps attempts to connectedRetryDelaysMs. */
    @Test
    fun connectedCatchUpRetryStopsWhenBackgroundedOrExhausted() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var foregroundUnlocked = true
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Failed))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { true },
                    connectedRetryDelaysMs = listOf(1_000L, 2_000L),
                    canRetryInForeground = { foregroundUnlocked },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, launches)
                assertTrue(owner.state.catchUpBackoffPending)

                // Backgrounding/locking during backoff prevents firing the retry and clears backoff state.
                foregroundUnlocked = false
                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(1, launches)
                assertFalse(owner.state.catchUpBackoffPending)

                // Returning to foreground resumes; retries stop cleanly once connectedRetryDelaysMs is exhausted.
                foregroundUnlocked = true
                owner.onRelaysConnected()
                runCurrent()
                advanceTimeBy(10_000L)
                runCurrent()
                assertEquals(4, launches)
                assertEquals(ChatListConnectionPhase.Idle, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** A relay drop during Idle or unobserving Attempting stream reopen clears ready memory and forces catch-up. */
    @Test
    fun relayDisconnectDuringIdleOrReopenForcesFreshCatchUp() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = true
            var freshLaunches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    launchFreshCatchUpRequest = {
                        freshLaunches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                    networkGeneration = { 9L },
                )
            try {
                // Establish Ready on session 1, then EOF -> Idle, followed by relay disconnect/reconnect.
                val first = owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)

                owner.finishSessionAttempt(first)
                assertEquals(ChatListConnectionPhase.Idle, owner.state.phase)
                relaysConnected = false
                owner.onRelaysDisconnected()
                relaysConnected = true

                val second = owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observeOrReconcileReopen(null)
                runCurrent()
                assertEquals(1, freshLaunches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)

                // Now drop relays while already in unobserving Attempting during stream reopen.
                owner.finishSessionAttempt(second)
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                relaysConnected = false
                owner.onRelaysDisconnected()
                relaysConnected = true

                owner.observeOrReconcileReopen(null)
                runCurrent()
                assertEquals(2, freshLaunches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }

    /** A racing onRelaysConnected ahead of observeOrReconcileReopen(null) does not relaunch catch-up. */
    @Test
    fun onRelaysConnectedAheadOfReopenDoesNotRelaunchCatchUp() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val pendingFresh = CompletableDeferred<AccountCatchUpResult>()
            var freshLaunches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    launchFreshCatchUpRequest = {
                        freshLaunches += 1
                        pendingFresh
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { true },
                    networkGeneration = { 9L },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.onRelaysConnected()
                runCurrent()
                assertEquals(1, freshLaunches)

                owner.observeOrReconcileReopen(null)
                runCurrent()
                assertEquals(1, freshLaunches)

                pendingFresh.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                runCurrent()
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }
}
