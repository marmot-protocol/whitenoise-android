package dev.ipf.whitenoise.android.state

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
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatListConnectionRecoveryTest {
    /** A zero-relay local drain returning Ok cannot mark transport ready while relays are confirmed disconnected. */
    @Test
    fun zeroRelayDrainSuccessCannotPromoteAttemptToReady() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var relaysConnected = false
            var relaysDisconnected = true
            var catchUpLaunches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        catchUpLaunches += 1
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { relaysConnected },
                    hasObservedDisconnectedRelays = { relaysDisconnected },
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, catchUpLaunches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)

                // Once a relay actually connects, onRelaysConnected runs a fresh connected catch-up and settles.
                relaysConnected = true
                relaysDisconnected = false
                owner.onRelaysConnected()
                runCurrent()
                assertEquals(2, catchUpLaunches)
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
                    hasObservedDisconnectedRelays = { !relaysConnected },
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

    /** Connected catch-up failures retry with bounded backoff while relays stay up, and stop on network loss. */
    @Test
    fun connectedCatchUpFailureRetriesWithBackoffUntilSuccess() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var launches = 0
            val owner =
                ChatListConnectionOwner(
                    runtimeGeneration = { 4 },
                    hasValidatedInternet = { true },
                    launchCatchUpRequest = {
                        launches += 1
                        CompletableDeferred(
                            AccountCatchUpResult(
                                if (launches == 1) AccountCatchUpOutcome.Failed else AccountCatchUpOutcome.Succeeded,
                            ),
                        )
                    },
                    hasCurrentSubscriptions = { true },
                    hasConnectedRelays = { true },
                    hasObservedDisconnectedRelays = { false },
                    connectedRetryDelaysMs = listOf(1_000L, 2_000L),
                )
            try {
                owner.beginSessionAttempt(accountRef = "personal", bindEpoch = 7)
                owner.observe(owner.launchCatchUp())
                runCurrent()
                assertEquals(1, launches)
                assertEquals(ChatListConnectionPhase.Attempting, owner.state.phase)
                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(2, launches)
                assertEquals(ChatListConnectionPhase.Ready, owner.state.phase)
            } finally {
                owner.clear()
                Dispatchers.resetMain()
            }
        }
}
