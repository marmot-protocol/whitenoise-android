package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.LocalShellHostLifecycleOwner
import dev.ipf.whitenoise.android.ui.settings.followRelayLivenessWhileStarted
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * The host's `ON_START` count and the last foreground it revalidated, kept per host lifecycle rather
 * than per composition.
 *
 * The chat list leaves composition while a conversation is open, and inside the shell it gets a new
 * scene lifecycle each time it returns. A count it remembered itself restarted at zero on every
 * return, and the `ON_START` replayed to its new observer read as a foreground resume, so each Back
 * from a conversation started a full account catch-up that held native storage while the next
 * conversation opened.
 */
private class HostForegroundEpoch {
    var epoch by mutableIntStateOf(0)
    private var revalidated: ForegroundRevalidation? = null
    private var observed = false

    /**
     * Records foreground [epoch] for [owner], [accountRef] and [runtimeGeneration] and returns true when
     * it was not already revalidated for them. The owner is held weakly, so a replaced controller is
     * not kept alive for the rest of the host's life.
     */
    fun claimRevalidation(
        epoch: Int,
        owner: Any,
        accountRef: String?,
        runtimeGeneration: Int,
    ): Boolean {
        val previous = revalidated
        val claimed =
            previous == null ||
                previous.owner.get() != owner ||
                previous.accountRef != accountRef ||
                previous.runtimeGeneration != runtimeGeneration ||
                previous.epoch != epoch
        if (claimed) revalidated = ForegroundRevalidation(WeakReference(owner), accountRef, runtimeGeneration, epoch)
        return claimed
    }

    /** Counts every later `ON_START`. The registration replay counts the start already under way. */
    fun observe(lifecycle: Lifecycle) {
        if (observed) return
        observed = true
        lifecycle.addObserver(LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_START) epoch++ })
    }
}

private class ForegroundRevalidation(
    val owner: WeakReference<Any>,
    val accountRef: String?,
    val runtimeGeneration: Int,
    val epoch: Int,
)

// Main thread only, like the lifecycles it is keyed by. Weak keys let a destroyed host go.
private val hostForegroundEpochs = WeakHashMap<Lifecycle, HostForegroundEpoch>()

/**
 * The foreground count of the shell's host lifecycle, or of the local lifecycle outside the shell.
 * Scene lifecycles are skipped because the shell recreates them on every return to the list.
 */
@Composable
private fun rememberHostForegroundEpoch(): HostForegroundEpoch {
    val lifecycle = (LocalShellHostLifecycleOwner.current ?: LocalLifecycleOwner.current).lifecycle
    val host = remember(lifecycle) { hostForegroundEpochs.getOrPut(lifecycle, ::HostForegroundEpoch) }
    DisposableEffect(host, lifecycle) {
        host.observe(lifecycle)
        onDispose { }
    }
    return host
}

/**
 * Counter that increments once per host `ON_START`, so a `LaunchedEffect` keyed on it can detect a
 * foreground resume distinctly from any other recomposition. It belongs to the host lifecycle, so a
 * composition that leaves and returns reads the same value instead of a new resume.
 */
@Composable
internal fun rememberConnectivityForegroundEpoch(): Int = rememberHostForegroundEpoch().epoch

/**
 * Whether the host activity is currently stopped.
 *
 * A Compose `LaunchedEffect` follows composition lifetime, not the host activity lifecycle, so a
 * retained chat-list composition keeps running through STOP unless something explicitly gates it.
 * [RelayConnectivityPollingEffect] uses this to suspend its periodic poll — and the readiness call
 * it can trigger — while nothing is on screen to show it (#2815). Locked-screen notification
 * delivery does not depend on this poll: it runs through the process-owned notification runtime and
 * `NotificationNetworkRecoveryCoordinator`, both scoped to the application, not this composition.
 */
@Composable
internal fun rememberChatListPollingStopped(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var stopped by
        remember(lifecycleOwner) {
            mutableStateOf(!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> stopped = true
                    Lifecycle.Event.ON_START -> stopped = false
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return stopped
}

/**
 * Polls relay health on a cadence that backs off once steady and connected, and nudges the
 * chat-list readiness check when relays read down with usable internet.
 *
 * Suspended entirely while [rememberChatListPollingStopped] reports the host activity stopped
 * (#2815): the poll delay, the relay-health read, and the readiness nudge all stop together, rather
 * than the surrounding timer running against a screen nobody can see. The poll resumes with one
 * fresh sample the instant the activity starts again. Takes its dependencies as callbacks, like the
 * sibling effects in this file, so a test can drive the loop under a manual clock without a real
 * [WhiteNoiseAppState] or [ChatsController].
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun RelayConnectivityPollingEffect(
    effectOwner: Any,
    displayed: ConnectivityBannerState,
    foregroundEpoch: Int,
    connectivitySignals: () -> ConnectivitySignals,
    relaysConnectedFlow: Flow<Boolean>,
    refreshRelayConnectivity: suspend () -> Unit,
    revalidateConnectionReadiness: () -> Unit,
    externalWakes: Flow<Unit> = emptyFlow(),
) {
    val currentDisplayed by rememberUpdatedState(displayed)
    val currentForegroundEpoch by rememberUpdatedState(foregroundEpoch)
    val stopped = rememberChatListPollingStopped()
    val currentStopped by rememberUpdatedState(stopped)
    LaunchedEffect(effectOwner, externalWakes) {
        val wakeEvents =
            relayPollWakeEvents(
                displayedStates = snapshotFlow { currentDisplayed },
                relaysConnected = relaysConnectedFlow,
                foregroundResumes = snapshotFlow { currentForegroundEpoch }.drop(1).map { },
                externalWakes = externalWakes,
            )
        snapshotFlow { currentStopped }.collectLatest { isStopped ->
            // A newer emission here — the activity stopping again — cancels whatever the previous
            // value started, which is exactly how collectLatest unwinds the running poll loop below.
            if (isStopped) return@collectLatest
            while (true) {
                refreshRelayConnectivity()
                val signals = connectivitySignals()
                if (!signals.hasConfirmedNoInternet && !signals.relaysConnected) {
                    revalidateConnectionReadiness()
                }
                val pollDelay = relayPollDelayMillis(currentDisplayed, signals.relaysConnected)
                val wakeSource = if (pollDelay == CONNECTIVITY_RELAY_POLL_MILLIS) externalWakes else wakeEvents
                withTimeoutOrNull(pollDelay) {
                    flow {
                        emitAll(wakeSource)
                        awaitCancellation()
                    }.first()
                }
            }
        }
    }
}

/**
 * Watches MDK's push-based relay liveness stream for the active account while the chat list is
 * started. Emissions trigger an immediate coalesced [onRelayLivenessChanged] snapshot read so
 * configured relay drops and reconnects appear without waiting for the fallback poll.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RelayLivenessPushEffect(
    appState: WhiteNoiseAppState,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    onRelayLivenessChanged: suspend () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val onChanged by rememberUpdatedState(onRelayLivenessChanged)
    LaunchedEffect(appState, activeAccountRef, runtimeGeneration, lifecycle) {
        val account = activeAccountRef ?: return@LaunchedEffect
        appState.followRelayLivenessWhileStarted(account, lifecycle) { nextSnapshot ->
            onChanged()
            while (true) {
                val next = nextSnapshot() ?: break
                if (next.isNotEmpty()) onChanged()
            }
        }
    }
}

/**
 * Reconciles [ChatListConnectionOwner] with observed relay liveness while the chat list is started:
 * relay drops move a Ready session back to Attempting without launching a zero-relay drain, and
 * every confirmed-connected state (including after recomposition) ensures a real connected catch-up
 * runs via idempotent [onRelaysConnected].
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Wires each screen-scoped relay-transition hook once.
internal fun RelayConnectedFollowUpEffect(
    effectOwner: Any,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    connectivitySignals: Flow<ConnectivitySignals>,
    onRelaysConnected: () -> Unit,
    onRelaysDisconnected: () -> Unit = {},
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notifyConnected by rememberUpdatedState(onRelaysConnected)
    val notifyDisconnected by rememberUpdatedState(onRelaysDisconnected)
    LaunchedEffect(effectOwner, activeAccountRef, runtimeGeneration, lifecycle, connectivitySignals) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            connectivitySignals
                .map { it.relaysConfirmedConnected to it.relaysConfirmedDisconnected }
                .distinctUntilChanged()
                .collect { (connected, disconnected) ->
                    when {
                        disconnected -> notifyDisconnected()
                        connected -> notifyConnected()
                    }
                }
        }
    }
}

internal fun onChatListNetworkAvailabilityChanged(
    controller: dev.ipf.whitenoise.android.state.ChatsController,
    online: Boolean,
) {
    if (online) {
        controller.refreshConnectionReadiness()
    } else {
        controller.invalidateConnectionReadinessOnNetworkLoss()
    }
}

/**
 * Re-evaluates chat-list readiness when active-default-network availability changes, independently
 * of OS validation. Retains the last foreground sample across STOP so START can reconcile a
 * change missed while backgrounded. An initial online sample is handled by the bind itself.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ActiveNetworkRefreshEffect(
    effectOwner: Any,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    connectivitySignals: Flow<ConnectivitySignals>,
    onAvailabilityChanged: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notifyAvailability by rememberUpdatedState(onAvailabilityChanged)
    LaunchedEffect(effectOwner, activeAccountRef, runtimeGeneration, lifecycle, connectivitySignals) {
        var lastOnline: Boolean? = null
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            connectivitySignals
                .map { !it.hasConfirmedNoInternet }
                .distinctUntilChanged()
                .collect { online ->
                    val previous = lastOnline
                    lastOnline = online
                    if (previous != online && (previous != null || !online)) {
                        notifyAvailability(online)
                    }
                }
        }
    }
}

/**
 * Revalidates chat-list readiness on the two edges the periodic poll would otherwise be alone in
 * catching: a foreground resume with an active default route, and relays reading disconnected while
 * that route is available. The caller supplies active-route availability as hasValidatedInternet.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Explicit lifecycle/relay dependencies keep the effect testable.
internal fun ConnectivityEdgeRefreshEffects(
    effectOwner: Any,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    hasValidatedInternet: Boolean,
    relaysConnected: Boolean,
    foregroundEpoch: Int,
    revalidateConnectionReadiness: () -> Unit,
    revalidateOnForeground: () -> Unit = revalidateConnectionReadiness,
    revalidateOnRelaySample: () -> Unit = revalidateConnectionReadiness,
) {
    val host = rememberHostForegroundEpoch()
    // Keyed on the route too: a foreground that starts offline claims its revalidation when the route
    // returns while the list is shown. That claim joins the network edge's attempt; left unclaimed, the
    // next return from Settings or a conversation would start a new attempt and restart catching up.
    LaunchedEffect(effectOwner, activeAccountRef, runtimeGeneration, foregroundEpoch, hasValidatedInternet) {
        // Returning from a conversation re-enters composition within the same foreground, which this
        // owner, account and runtime already revalidated.
        if (
            foregroundEpoch > 0 &&
            hasValidatedInternet &&
            host.claimRevalidation(foregroundEpoch, effectOwner, activeAccountRef, runtimeGeneration)
        ) {
            revalidateOnForeground()
        }
    }
    LaunchedEffect(effectOwner, activeAccountRef, runtimeGeneration, relaysConnected) {
        if (hasValidatedInternet && !relaysConnected) revalidateOnRelaySample()
    }
}
