package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ChatListConnectionState
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatListConnectivityBannerTest {
    @Test fun blockedOsProbeDoesNotOverrideForegroundConnectionEvidence() {
        val signals = ConnectivitySignals(hasValidatedInternet = false, hasActiveNetwork = true)
        assertEquals(
            ConnectivityBannerTarget.Connecting,
            target(signals.hasAppNetwork, connectionState(ChatListConnectionPhase.Attempting)),
        )
        assertEquals(
            ConnectivityBannerTarget.Connected,
            target(signals.hasAppNetwork, connectionState(ChatListConnectionPhase.Ready)),
        )
        assertEquals(
            ConnectivityBannerTarget.NoAttempt,
            target(signals.hasAppNetwork, connectionState(ChatListConnectionPhase.Idle)),
        )
        assertEquals(
            ConnectivityBannerTarget.Offline,
            target(
                signals.copy(hasActiveNetwork = false).hasAppNetwork,
                connectionState(ChatListConnectionPhase.Ready),
            ),
        )
    }

    @Test fun reducerKeepsInternetAttemptAndReadinessSeparate() {
        val idle = connectionState(ChatListConnectionPhase.Idle)
        val validating = connectionState(ChatListConnectionPhase.Validating)
        val attempting = connectionState(ChatListConnectionPhase.Attempting)
        val ready = connectionState(ChatListConnectionPhase.Ready)
        assertEquals(ConnectivityBannerTarget.Offline, target(hasValidatedInternet = false, state = attempting))
        assertEquals(ConnectivityBannerTarget.NoAttempt, target(hasValidatedInternet = true, state = idle))
        assertEquals(ConnectivityBannerTarget.NoAttempt, target(hasValidatedInternet = true, state = validating))
        assertEquals(ConnectivityBannerTarget.Connecting, target(hasValidatedInternet = true, state = attempting))
        assertEquals(ConnectivityBannerTarget.Connected, target(hasValidatedInternet = true, state = ready))
    }

    @Test fun inactiveAccountAndStaleRuntimeCannotSupplyStatus() {
        val otherAccount = connectionState(ChatListConnectionPhase.Ready).copy(accountRef = "work")
        val oldRuntime = connectionState(ChatListConnectionPhase.Ready).copy(runtimeGeneration = 8)
        assertEquals(ConnectivityBannerTarget.NoAttempt, target(true, otherAccount))
        assertEquals(ConnectivityBannerTarget.NoAttempt, target(true, oldRuntime))
        assertEquals(ConnectivityBannerTarget.Offline, target(false, otherAccount))
        assertEquals(ConnectivityBannerTarget.Offline, target(false, oldRuntime))
        assertEquals(
            ConnectivityBannerTarget.NoAttempt,
            connectivityBannerTarget(
                hasValidatedInternet = false,
                activeAccountRef = null,
                runtimeGeneration = RUNTIME_GENERATION,
                connectionState = connectionState(ChatListConnectionPhase.Attempting),
            ),
        )
    }

    @Test fun firstCollectedProblemFrameIsVisibleWithoutADebounce() {
        assertEquals(
            ConnectivityBannerState.Offline,
            initialConnectivityBannerState(ConnectivityBannerTarget.Offline).displayed,
        )
        assertEquals(
            ConnectivityBannerState.Connecting,
            initialConnectivityBannerState(ConnectivityBannerTarget.Connecting).displayed,
        )
    }

    @Test fun onlyExplicitReadinessEarnsAConnectedFlash() {
        val waitingWithoutAnAttempt =
            connectivityBannerNext(problemPresentation(), ConnectivityBannerTarget.NoAttempt)
        assertEquals(ConnectivityBannerState.Hidden, waitingWithoutAnAttempt.displayed)
        assertEquals(
            ConnectivityBannerState.JustConnected,
            connectivityBannerNext(waitingWithoutAnAttempt, ConnectivityBannerTarget.Connected).displayed,
        )
        assertEquals(
            ConnectivityBannerState.JustConnected,
            connectivityBannerNext(problemPresentation(), ConnectivityBannerTarget.Connected).displayed,
        )
        assertEquals(
            ConnectivityBannerState.JustConnected,
            connectivityBannerNext(
                problemPresentation(ConnectivityBannerState.Offline),
                ConnectivityBannerTarget.Connected,
            ).displayed,
        )
        assertEquals(
            ConnectivityBannerState.Hidden,
            connectivityBannerNext(
                ConnectivityBannerPresentation(
                    ConnectivityBannerState.Hidden,
                    recoveryPending = false,
                    target = ConnectivityBannerTarget.NoAttempt,
                ),
                ConnectivityBannerTarget.Connected,
            ).displayed,
        )
        assertTrue(CONNECTIVITY_BANNER_FLASH_MILLIS <= 1_000L)
    }

    @Test fun problemStatesSwitchDirectlyOnAuthoritativeEdges() {
        assertEquals(
            ConnectivityBannerState.Offline,
            connectivityBannerNext(problemPresentation(), ConnectivityBannerTarget.Offline).displayed,
        )
        assertEquals(
            ConnectivityBannerState.Connecting,
            connectivityBannerNext(
                problemPresentation(ConnectivityBannerState.Offline),
                ConnectivityBannerTarget.Connecting,
            ).displayed,
        )
    }

    @Test fun genuineDisconnectRetryStillShowsConnectingAndBoundedRecoveryConfirmation() {
        val steady =
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.Hidden,
                recoveryPending = false,
                target = ConnectivityBannerTarget.Connected,
            )
        val retrying = connectivityBannerNext(steady, ConnectivityBannerTarget.Connecting)
        val recovered = connectivityBannerNext(retrying, ConnectivityBannerTarget.Connected)
        assertEquals(ConnectivityBannerState.Connecting, retrying.displayed)
        assertTrue(retrying.recoveryPending)
        assertEquals(ConnectivityBannerState.JustConnected, recovered.displayed)
        assertEquals(false, recovered.recoveryPending)
        assertTrue(CONNECTIVITY_BANNER_FLASH_MILLIS <= 1_000L)
    }

    /** Readiness without fresh recovery evidence shows catching up and keeps the reconnect pending (#5280). */
    @Test fun readinessWithoutSettledRecoveryKeepsCatchingUp() {
        for (recovery in listOf(MessageRecoveryEvidence.Unknown, MessageRecoveryEvidence.Outstanding)) {
            val ready = connectivityBannerNext(problemPresentation(), ConnectivityBannerTarget.Connected, recovery)
            assertEquals(ConnectivityBannerState.CatchingUp, ready.displayed)
            assertTrue(ready.recoveryPending)
            assertTrue(ready.needsRecoveryRead)
        }
        val requested =
            connectivityBannerNext(
                problemPresentation(),
                ConnectivityBannerTarget.Connected,
                MessageRecoveryEvidence.Unknown,
            ).copy(recoveryReadFloor = 4L)
        assertFalse(requested.needsRecoveryRead)
        val stillRecovering =
            connectivityBannerNext(requested, ConnectivityBannerTarget.Connected, MessageRecoveryEvidence.Outstanding)
        assertEquals(ConnectivityBannerState.CatchingUp, stillRecovering.displayed)
        assertEquals(4L, stillRecovering.recoveryReadFloor)
        val settled =
            connectivityBannerNext(stillRecovering, ConnectivityBannerTarget.Connected, MessageRecoveryEvidence.Settled)
        assertEquals(ConnectivityBannerState.JustConnected, settled.displayed)
        assertFalse(settled.recoveryPending)
        assertFalse(settled.needsRecoveryRead)
    }

    /** Losing the connection or the attempt drops the earlier read request, so the next reconnect asks again. */
    @Test fun anotherDisconnectNeedsItsOwnRecoveryRead() {
        val catchingUp =
            connectivityBannerNext(
                problemPresentation(),
                ConnectivityBannerTarget.Connected,
                MessageRecoveryEvidence.Outstanding,
            ).copy(recoveryReadFloor = 4L)
        val interruptions =
            listOf(
                ConnectivityBannerTarget.Offline,
                ConnectivityBannerTarget.Connecting,
                ConnectivityBannerTarget.NoAttempt,
            )
        for (target in interruptions) {
            val next = connectivityBannerNext(catchingUp, target, MessageRecoveryEvidence.Outstanding)
            assertNull(next.recoveryReadFloor)
            assertTrue(next.recoveryPending)
            val ready =
                connectivityBannerNext(next, ConnectivityBannerTarget.Connected, MessageRecoveryEvidence.Unknown)
            assertEquals(ConnectivityBannerState.CatchingUp, ready.displayed)
            assertTrue(ready.needsRecoveryRead)
        }
    }

    /** A reconnect still catching up when the list left composition is restored as catching up, needing a new read. */
    @Test fun restoredPendingReconnectStaysCatchingUp() {
        val connected = initialConnectivityBannerState(ConnectivityBannerTarget.Connected, recoveryPending = true)
        assertEquals(ConnectivityBannerState.CatchingUp, connected.displayed)
        assertEquals(MessageRecoveryEvidence.Unknown, connected.recovery)
        assertTrue(connected.needsRecoveryRead)
        val noAttempt = initialConnectivityBannerState(ConnectivityBannerTarget.NoAttempt, recoveryPending = true)
        assertEquals(ConnectivityBannerState.Hidden, noAttempt.displayed)
        assertTrue(noAttempt.recoveryPending)
        assertEquals(
            ConnectivityBannerState.Hidden,
            initialConnectivityBannerState(ConnectivityBannerTarget.Connected).displayed,
        )
    }

    /** Without a pending reconnect, routine history recovery never shows in the top bar (#4753). */
    @Test fun steadyConnectedNeverShowsRoutineCatchingUp() {
        val steady =
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.Hidden,
                recoveryPending = false,
                target = ConnectivityBannerTarget.Connected,
            )
        val next =
            connectivityBannerNext(steady, ConnectivityBannerTarget.Connected, MessageRecoveryEvidence.Outstanding)
        assertEquals(ConnectivityBannerState.Hidden, next.displayed)
        assertFalse(next.needsRecoveryRead)
        assertEquals(
            CONNECTIVITY_RELAY_POLL_MILLIS,
            relayPollDelayMillis(ConnectivityBannerState.CatchingUp, relaysConnected = true),
        )
        assertEquals(
            CONNECTIVITY_RELAY_POLL_MILLIS,
            relayPollDelayMillis(ConnectivityBannerState.CatchingUp, relaysConnected = false),
        )
    }

    /** Relay drops show Connecting regardless of catch-up phase, and never flash Connected with 0 relays up. */
    @Test fun relayDisconnectShowsConnectingAcrossAllConnectionPhases() {
        val disconnected =
            ConnectivitySignals(
                hasValidatedInternet = true,
                hasActiveNetwork = true,
                relaysConnected = false,
                relayHealthObserved = true,
                relayTotalCount = 3,
                relayConnectedCount = 0,
            )
        for (phase in ChatListConnectionPhase.entries) {
            assertEquals(
                "phase=$phase must show Connecting when relays are confirmed disconnected",
                ConnectivityBannerTarget.Connecting,
                connectivityBannerTarget(disconnected, ACTIVE_ACCOUNT, RUNTIME_GENERATION, connectionState(phase)),
            )
        }
        // Signed-out still stays hidden.
        assertEquals(
            ConnectivityBannerTarget.NoAttempt,
            connectivityBannerTarget(
                disconnected,
                null,
                RUNTIME_GENERATION,
                connectionState(ChatListConnectionPhase.Idle),
            ),
        )
    }

    /** Once relays connect during an active attempt, target progresses immediately from Connecting to Updating. */
    @Test fun connectedAttemptProgressesFromConnectingToCatchingUpThenConnected() {
        val connectingSignals =
            ConnectivitySignals(
                hasValidatedInternet = true,
                hasActiveNetwork = true,
                relaysConnected = false,
                relayHealthObserved = true,
                relayTotalCount = 3,
                relayConnectedCount = 0,
            )
        val connectedSignals =
            connectingSignals.copy(relaysConnected = true, relayConnectedCount = 2)
        val offline = initialConnectivityBannerState(ConnectivityBannerTarget.Offline)
        val connectingTarget =
            connectivityBannerTarget(
                connectingSignals,
                ACTIVE_ACCOUNT,
                RUNTIME_GENERATION,
                connectionState(ChatListConnectionPhase.Attempting),
            )
        assertEquals(ConnectivityBannerTarget.Connecting, connectingTarget)
        val connecting = connectivityBannerNext(offline, connectingTarget, MessageRecoveryEvidence.Unknown)
        assertEquals(ConnectivityBannerState.Connecting, connecting.displayed)

        val updatingTarget =
            connectivityBannerTarget(
                connectedSignals,
                ACTIVE_ACCOUNT,
                RUNTIME_GENERATION,
                connectionState(ChatListConnectionPhase.Attempting),
            )
        assertEquals(ConnectivityBannerTarget.Updating, updatingTarget)
        val catchingUp = connectivityBannerNext(connecting, updatingTarget, MessageRecoveryEvidence.Unknown)
        assertEquals(ConnectivityBannerState.CatchingUp, catchingUp.displayed)
        assertTrue(catchingUp.sawDisconnectedBanner)
        assertFalse(catchingUp.needsRecoveryRead)

        val readyTarget =
            connectivityBannerTarget(
                connectedSignals,
                ACTIVE_ACCOUNT,
                RUNTIME_GENERATION,
                connectionState(ChatListConnectionPhase.Ready),
            )
        val awaitingRead = connectivityBannerNext(catchingUp, readyTarget, MessageRecoveryEvidence.Unknown)
        assertEquals(ConnectivityBannerState.CatchingUp, awaitingRead.displayed)
        assertTrue(awaitingRead.needsRecoveryRead)

        val settled = connectivityBannerNext(awaitingRead, readyTarget, MessageRecoveryEvidence.Settled)
        assertEquals(ConnectivityBannerState.JustConnected, settled.displayed)
    }

    /** Confirmed OS offline signals yield Offline, while connected relays veto false Offline on blocked probes. */
    @Test fun osOfflineSignalsDifferentiateNoInternetWhileConnectedRelaysVetoBlockedProbes() {
        val ready = connectionState(ChatListConnectionPhase.Ready)
        val vpnWithoutPhysical =
            ConnectivitySignals(
                hasActiveNetwork = true,
                defaultNetworkIsVpn = true,
                hasPhysicalInternetNetwork = false,
            )
        val captivePortal =
            ConnectivitySignals(
                hasActiveNetwork = true,
                activeNetworkHasCaptivePortal = true,
            )
        val validationLost =
            ConnectivitySignals(
                hasActiveNetwork = true,
                validationLostOnActiveNetwork = true,
            )
        assertEquals(
            ConnectivityBannerTarget.Offline,
            connectivityBannerTarget(vpnWithoutPhysical, ACTIVE_ACCOUNT, RUNTIME_GENERATION, ready),
        )
        assertEquals(
            ConnectivityBannerTarget.Offline,
            connectivityBannerTarget(captivePortal, ACTIVE_ACCOUNT, RUNTIME_GENERATION, ready),
        )
        assertEquals(
            ConnectivityBannerTarget.Offline,
            connectivityBannerTarget(validationLost, ACTIVE_ACCOUNT, RUNTIME_GENERATION, ready),
        )

        // Connected relays over a physical route veto captive-portal / validation-loss (GrapheneOS invariant).
        val grapheneConnected =
            ConnectivitySignals(
                hasActiveNetwork = true,
                hasValidatedInternet = false,
                hasPhysicalInternetNetwork = true,
                activeNetworkHasCaptivePortal = true,
                validationLostOnActiveNetwork = true,
                relaysConnected = true,
                relayHealthObserved = true,
                relayTotalCount = 2,
                relayConnectedCount = 2,
            )
        assertEquals(
            ConnectivityBannerTarget.Connected,
            connectivityBannerTarget(grapheneConnected, ACTIVE_ACCOUNT, RUNTIME_GENERATION, ready),
        )
    }

    /** A zero-relay pool at startup is unknown (neither confirmed connected nor confirmed disconnected). */
    @Test fun zeroRelayPoolAtStartupIsUnknownAndShowsConnectingDuringAttempt() {
        val zeroPool =
            ConnectivitySignals(
                hasActiveNetwork = true,
                hasValidatedInternet = true,
                relayHealthObserved = true,
                relayTotalCount = 0,
                relayConnectedCount = 0,
            )
        assertFalse(zeroPool.relaysConfirmedConnected)
        assertFalse(zeroPool.relaysConfirmedDisconnected)
        assertEquals(
            ConnectivityBannerTarget.Connecting,
            connectivityBannerTarget(
                zeroPool,
                ACTIVE_ACCOUNT,
                RUNTIME_GENERATION,
                connectionState(ChatListConnectionPhase.Attempting),
            ),
        )
    }

    /** Updating without having displayed Offline or Connecting never manufactures a Connected flash. */
    @Test fun updatingWithoutPriorDisconnectedBannerClearsDirectlyToHidden() {
        val steady =
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.Hidden,
                recoveryPending = false,
                target = ConnectivityBannerTarget.Connected,
                sawDisconnectedBanner = false,
            )
        val updating =
            connectivityBannerNext(steady, ConnectivityBannerTarget.Updating, MessageRecoveryEvidence.Unknown)
        assertEquals(ConnectivityBannerState.CatchingUp, updating.displayed)
        assertFalse(updating.sawDisconnectedBanner)
        val settled =
            connectivityBannerNext(updating, ConnectivityBannerTarget.Connected, MessageRecoveryEvidence.Settled)
        assertEquals(ConnectivityBannerState.Hidden, settled.displayed)
    }

    @Test fun steadyStateConnectedNeverPollsOnTheFastCadence() {
        assertEquals(
            CONNECTIVITY_RELAY_STEADY_POLL_MILLIS,
            relayPollDelayMillis(ConnectivityBannerState.Hidden, relaysConnected = true),
        )
    }

    @Test fun degradedStateKeepsTheFallbackPollResponsive() {
        assertEquals(
            CONNECTIVITY_RELAY_POLL_MILLIS,
            relayPollDelayMillis(ConnectivityBannerState.Connecting, relaysConnected = false),
        )
        assertEquals(
            CONNECTIVITY_RELAY_POLL_MILLIS,
            relayPollDelayMillis(ConnectivityBannerState.Hidden, relaysConnected = false),
        )
    }

    @Test fun steadyBackoffRunsTheFullWindowWithoutAnEdge() =
        runTest {
            val woke =
                withTimeoutOrNull(CONNECTIVITY_RELAY_STEADY_POLL_MILLIS) {
                    relayPollWakeEvents(
                        displayedStates = MutableStateFlow(ConnectivityBannerState.Hidden),
                        relaysConnected = MutableStateFlow(true),
                        foregroundResumes = MutableSharedFlow(),
                    ).first()
                }
            assertNull(woke)
        }

    @Test fun relayLossAndForegroundResumeWakeFallbackPolling() =
        runTest {
            val relays = MutableStateFlow(true)
            val resumes = MutableSharedFlow<Unit>()
            val relayWake =
                async {
                    withTimeoutOrNull(CONNECTIVITY_RELAY_STEADY_POLL_MILLIS) {
                        relayPollWakeEvents(
                            displayedStates = MutableStateFlow(ConnectivityBannerState.Hidden),
                            relaysConnected = relays,
                            foregroundResumes = MutableSharedFlow(),
                        ).first()
                    }
                }
            val resumeWake =
                async {
                    withTimeoutOrNull(CONNECTIVITY_RELAY_STEADY_POLL_MILLIS) {
                        relayPollWakeEvents(
                            displayedStates = MutableStateFlow(ConnectivityBannerState.Hidden),
                            relaysConnected = MutableStateFlow(true),
                            foregroundResumes = resumes,
                        ).first()
                    }
                }
            runCurrent()
            relays.value = false
            resumes.emit(Unit)
            assertNotNull(relayWake.await())
            assertNotNull(resumeWake.await())
        }

    @Test fun noAttemptResetDuringConnectedFlashNeverMarksFlashCompleted() {
        val connected = connectivityBannerNext(problemPresentation(), ConnectivityBannerTarget.Connected)
        assertEquals(ConnectivityBannerState.JustConnected, connected.displayed)
        assertFalse(connected.connectedFlashCompleted)
        val reset = connectivityBannerNext(connected, ConnectivityBannerTarget.NoAttempt)
        assertEquals(ConnectivityBannerState.Hidden, reset.displayed)
        assertFalse(reset.connectedFlashCompleted)
    }

    @Test fun relayHealthIsFallbackEvidenceOnly() {
        assertEquals(false, relaysConnectedFromHealth(connectedRelays = 0, totalRelays = 4))
        assertEquals(true, relaysConnectedFromHealth(connectedRelays = 1, totalRelays = 4))
        assertEquals(true, relaysConnectedFromHealth(connectedRelays = 0, totalRelays = 0))
        assertEquals(false, relaysConnectedOnNetworkChange(isOnline = false, cached = true))
    }

    private fun target(
        hasValidatedInternet: Boolean,
        state: ChatListConnectionState,
    ): ConnectivityBannerTarget =
        connectivityBannerTarget(
            hasValidatedInternet = hasValidatedInternet,
            activeAccountRef = ACTIVE_ACCOUNT,
            runtimeGeneration = RUNTIME_GENERATION,
            connectionState = state,
        )

    private fun connectionState(phase: ChatListConnectionPhase): ChatListConnectionState =
        ChatListConnectionState(
            accountRef = ACTIVE_ACCOUNT,
            runtimeGeneration = RUNTIME_GENERATION,
            bindEpoch = 3L,
            sessionAttemptId = 5L,
            evidenceEpoch = 7L,
            phase = phase,
        )

    private fun problemPresentation(displayed: ConnectivityBannerState = ConnectivityBannerState.Connecting) =
        ConnectivityBannerPresentation(
            displayed = displayed,
            recoveryPending = true,
            target =
                if (displayed == ConnectivityBannerState.Offline) {
                    ConnectivityBannerTarget.Offline
                } else {
                    ConnectivityBannerTarget.Connecting
                },
        )

    private companion object {
        const val ACTIVE_ACCOUNT = "personal"
        const val RUNTIME_GENERATION = 9
    }
}
