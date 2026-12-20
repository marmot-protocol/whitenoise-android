package dev.ipf.whitenoise.android.ui.chats

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.AccountCatchUpOutcome
import dev.ipf.whitenoise.android.state.AccountCatchUpResult
import dev.ipf.whitenoise.android.state.CHAT_LIST_CATCHING_UP_CAP_MS
import dev.ipf.whitenoise.android.state.ChatListConnectionOwner
import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * End-to-end invariant-gate coverage wiring real [ChatListConnectionOwner], screen connectivity
 * effects, and [rememberConnectivityBannerPresentation] across relay drops, reconnects, recovery
 * settlement, and composition teardown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class ChatListRelayRecoveryLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Confirmed relay drop keeps Connecting visible without dispatching a zero-relay catch-up;
     * reconnect moves to Catching up, does not trip the 30s cap before Ready on the main Looper,
     * requests recovery status after Ready, and flashes Connected only once recovery settles.
     */
    @Test fun relayDropKeepsConnectingAndReconnectSettlesAfterRecoveryRead() {
        val harness = RelayRecoveryHarness(composeRule)
        try {
            harness.mount()
            assertEquals(ChatListConnectionPhase.Ready, harness.owner.state.phase)
            assertEquals(ConnectivityBannerState.Hidden, harness.displayed)
            assertEquals(1, harness.catchUpLaunches)

            // Relay drop moves to Connecting with zero catch-up dispatched while relays are down.
            harness.setRelaysConnected(false)
            assertEquals(ConnectivityBannerState.Connecting, harness.displayed)
            assertEquals(1, harness.catchUpLaunches)

            // Reconnect immediately enters Catching up and starts one fresh connected catch-up.
            harness.setRelaysConnected(true)
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(2, harness.catchUpLaunches)

            // Advancing both Compose and main Looper clocks past 30s during Updating must NOT trip the cap.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(CHAT_LIST_CATCHING_UP_CAP_MS + 1_000L))
            composeRule.mainClock.advanceTimeBy(CHAT_LIST_CATCHING_UP_CAP_MS + 1_000L)
            composeRule.waitForIdle()
            assertNull(harness.owner.catchingUpCapReached)
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(0, harness.recoveryReads)

            // Catch-up finishes -> Ready -> recovery read is requested before Connected can flash.
            harness.completeReconnectCatchUp()
            assertEquals(ChatListConnectionPhase.Ready, harness.owner.state.phase)
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(1, harness.recoveryReads)

            // Recovery settles -> flashes Connected once, then hides after the flash duration.
            harness.settleRecovery()
            assertEquals(ConnectivityBannerState.JustConnected, harness.displayed)
            composeRule.mainClock.advanceTimeBy(CONNECTIVITY_BANNER_FLASH_MILLIS + 100L)
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Hidden, harness.displayed)
        } finally {
            harness.close()
        }
    }

    /** Leaving and returning during Updating with no prior Offline/Connecting never flashes Connected. */
    @Test fun leavingAndReturningDuringUpdatingWithoutPriorDisconnectClearsToHidden() {
        val pendingCatchUp = CompletableDeferred<AccountCatchUpResult>()
        val owner =
            ChatListConnectionOwner(
                runtimeGeneration = { RUNTIME_GENERATION },
                hasValidatedInternet = { true },
                launchCatchUpRequest = { pendingCatchUp },
                hasCurrentSubscriptions = { true },
                hasConnectedRelays = { true },
            )
        owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
        owner.observe(owner.launchCatchUp())
        var mounted by mutableStateOf(true)
        var recoverySettled by mutableStateOf(false)
        var displayed = ConnectivityBannerState.Hidden
        try {
            composeRule.setContent {
                if (mounted) {
                    val target =
                        connectivityBannerTarget(
                            RELAY_CONNECTED_SIGNALS,
                            ACCOUNT,
                            RUNTIME_GENERATION,
                            owner.state,
                        )
                    displayed =
                        rememberConnectivityBannerPresentation(
                            owner = Unit,
                            accountRef = ACCOUNT,
                            runtimeGeneration = RUNTIME_GENERATION,
                            target = target,
                            recoveryEvidence = { floor ->
                                if (floor != null && recoverySettled) {
                                    MessageRecoveryEvidence.Settled
                                } else {
                                    MessageRecoveryEvidence.Unknown
                                }
                            },
                            requestRecoveryRead = { 1L },
                            connection = owner,
                        ).displayed
                }
            }
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.CatchingUp, displayed)
            mounted = false
            composeRule.waitForIdle()
            mounted = true
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.CatchingUp, displayed)
            pendingCatchUp.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
            recoverySettled = true
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Hidden, displayed)
        } finally {
            owner.clear()
        }
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val RUNTIME_GENERATION = 9
    }
}

private val RELAY_DISCONNECTED_SIGNALS =
    ConnectivitySignals(
        hasActiveNetwork = true,
        hasValidatedInternet = true,
        relaysConnected = false,
        relayHealthObserved = true,
        relayTotalCount = 3,
        relayConnectedCount = 0,
    )

private val RELAY_CONNECTED_SIGNALS =
    RELAY_DISCONNECTED_SIGNALS.copy(relaysConnected = true, relayConnectedCount = 2)

private class RelayRecoveryHarness(
    private val composeRule: ComposeContentTestRule,
) {
    private val signals = MutableStateFlow(RELAY_CONNECTED_SIGNALS)
    private val reconnectCatchUp = CompletableDeferred<AccountCatchUpResult>()
    private val lifecycleOwner = SimpleStartedLifecycleOwner()
    private var recoverySettled by mutableStateOf(false)
    var catchUpLaunches = 0
    var recoveryReads = 0
    var displayed = ConnectivityBannerState.Hidden
    val owner =
        ChatListConnectionOwner(
            runtimeGeneration = { RELAY_HARNESS_RUNTIME_GENERATION },
            hasValidatedInternet = { !signals.value.hasConfirmedNoInternet },
            launchCatchUpRequest = {
                catchUpLaunches += 1
                CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
            },
            launchFreshCatchUpRequest = {
                catchUpLaunches += 1
                reconnectCatchUp
            },
            hasCurrentSubscriptions = { true },
            hasConnectedRelays = { signals.value.relaysConfirmedConnected },
        )

    /** Starts in Ready and mounts the real banner presentation alongside RelayConnectedFollowUpEffect. */
    fun mount() {
        owner.beginSessionAttempt(RELAY_HARNESS_ACCOUNT, bindEpoch = 1L)
        owner.observe(owner.launchCatchUp())
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val liveSignals by signals.collectAsState()
                val target =
                    connectivityBannerTarget(
                        liveSignals,
                        RELAY_HARNESS_ACCOUNT,
                        RELAY_HARNESS_RUNTIME_GENERATION,
                        owner.state,
                    )
                displayed =
                    rememberConnectivityBannerPresentation(
                        owner = Unit,
                        accountRef = RELAY_HARNESS_ACCOUNT,
                        runtimeGeneration = RELAY_HARNESS_RUNTIME_GENERATION,
                        target = target,
                        recoveryEvidence = { floor ->
                            if (floor != null && recoverySettled) {
                                MessageRecoveryEvidence.Settled
                            } else {
                                MessageRecoveryEvidence.Unknown
                            }
                        },
                        requestRecoveryRead = { (++recoveryReads).toLong() },
                        connection = owner,
                    ).displayed
                RelayConnectedFollowUpEffect(
                    effectOwner = Unit,
                    activeAccountRef = RELAY_HARNESS_ACCOUNT,
                    runtimeGeneration = RELAY_HARNESS_RUNTIME_GENERATION,
                    connectivitySignals = signals,
                    onRelaysConnected = owner::onRelaysConnected,
                    onRelaysDisconnected = owner::onRelaysDisconnected,
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Publishes a confirmed connected or disconnected relay sample and settles composition. */
    fun setRelaysConnected(connected: Boolean) {
        composeRule.runOnUiThread {
            signals.value = if (connected) RELAY_CONNECTED_SIGNALS else RELAY_DISCONNECTED_SIGNALS
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Completes the post-reconnect connected catch-up and settles composition. */
    fun completeReconnectCatchUp() {
        composeRule.runOnUiThread {
            reconnectCatchUp.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Marks MDK recovery settled and advances composition. */
    fun settleRecovery() {
        composeRule.runOnUiThread {
            recoverySettled = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Tears down the connection owner scope. */
    fun close() = owner.clear()

    private companion object {
        const val RELAY_HARNESS_ACCOUNT = "personal"
        const val RELAY_HARNESS_RUNTIME_GENERATION = 9
    }
}

private class SimpleStartedLifecycleOwner : LifecycleOwner {
    private val registry =
        LifecycleRegistry(this).apply {
            handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            handleLifecycleEvent(Lifecycle.Event.ON_START)
            handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

    override val lifecycle: Lifecycle get() = registry
}
