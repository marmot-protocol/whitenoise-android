package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.state.ChatListConnectionOwner
import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ChatListConnectionState
import dev.ipf.whitenoise.android.state.ChatListPendingRecovery
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConnectivityBannerTransition
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.messageRecovery
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.CloudOff
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Banner states. Steady-state connected renders nothing — transient only. [CatchingUp] follows a reconnect while
 * MDK has not yet confirmed that message recovery finished; only that confirmation earns [JustConnected].
 */
internal enum class ConnectivityBannerState { Hidden, Offline, Connecting, CatchingUp, JustConnected }

/** Maps rendered status to a closed diagnostic label without user-controlled display text. */
private fun ConnectivityBannerState.diagnosticPhase(): PerformancePhase =
    when (this) {
        ConnectivityBannerState.Hidden -> PerformancePhase.CONNECTION_BANNER_HIDDEN
        ConnectivityBannerState.Offline -> PerformancePhase.CONNECTION_BANNER_OFFLINE
        ConnectivityBannerState.Connecting -> PerformancePhase.CONNECTION_BANNER_CONNECTING
        ConnectivityBannerState.CatchingUp -> PerformancePhase.CONNECTION_BANNER_CATCHING_UP
        ConnectivityBannerState.JustConnected -> PerformancePhase.CONNECTION_BANNER_CONNECTED
    }

internal enum class ConnectivityBannerTarget { Offline, NoAttempt, Connecting, Connected }

/**
 * [recovery] is the message-recovery input this presentation was reduced from. [recoveryReadFloor] is the recovery
 * status read requested once the current reconnect reached [ConnectivityBannerTarget.Connected]; only reads that
 * began at or after it can settle the reconnect. [recoveryReadAttempt] is the connection attempt that requested it, so
 * a later attempt never inherits the floor even when no other target was rendered between them.
 */
internal data class ConnectivityBannerPresentation(
    val displayed: ConnectivityBannerState,
    val recoveryPending: Boolean,
    val target: ConnectivityBannerTarget,
    val recovery: MessageRecoveryEvidence = MessageRecoveryEvidence.Settled,
    val recoveryReadFloor: Long? = null,
    val recoveryReadAttempt: Long? = null,
    val connectedFlashCompleted: Boolean = false,
) {
    /** Whether a pending reconnect has reached readiness without requesting its own recovery status read yet. */
    val needsRecoveryRead: Boolean
        get() = recoveryPending && target == ConnectivityBannerTarget.Connected && recoveryReadFloor == null

    /** Maps rendered status and flash completion to a closed diagnostic transition. */
    fun diagnosticTransition(): ConnectivityBannerTransition =
        ConnectivityBannerTransition(
            phase = displayed.diagnosticPhase(),
            connectedFlashCompleted = connectedFlashCompleted,
        )
}

/** Raw target from independent internet, active-attempt, and application-ready inputs. */
internal fun connectivityBannerTarget(
    hasValidatedInternet: Boolean,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    connectionState: ChatListConnectionState,
): ConnectivityBannerTarget =
    when {
        activeAccountRef == null -> ConnectivityBannerTarget.NoAttempt
        !hasValidatedInternet -> ConnectivityBannerTarget.Offline
        connectionState.accountRef != activeAccountRef ||
            connectionState.runtimeGeneration != runtimeGeneration -> ConnectivityBannerTarget.NoAttempt
        connectionState.phase == ChatListConnectionPhase.Validating -> ConnectivityBannerTarget.NoAttempt
        connectionState.phase == ChatListConnectionPhase.Attempting -> ConnectivityBannerTarget.Connecting
        connectionState.phase == ChatListConnectionPhase.Ready -> ConnectivityBannerTarget.Connected
        else -> ConnectivityBannerTarget.NoAttempt
    }

/**
 * Maps a relay-health snapshot to the banner's connectivity signal. Zero
 * configured relays means there is nothing to connect to — signed-out or a
 * bare runtime — so the banner has nothing to complain about.
 */
internal fun relaysConnectedFromHealth(
    connectedRelays: Int,
    totalRelays: Int,
): Boolean = totalRelays == 0 || connectedRelays > 0

/**
 * The clamp applied to every relay-signal write: [isOnline] is the supplied
 * active-default-route availability, not OS internet validation. Foreground
 * relay sampling can report connected on an unvalidated route. Without an active
 * route, no relays are connected, whatever a stale health snapshot claims.
 * Restoring a route therefore keeps the signal false until a fresh
 * [relaysConnectedFromHealth] sample proves recovery — a quick offline/online
 * bounce, an offline startup seed, or a poll racing the transition can never
 * flash success off stale state.
 */
internal fun relaysConnectedOnNetworkChange(
    isOnline: Boolean,
    cached: Boolean,
): Boolean = isOnline && cached

/**
 * Shapes the raw target into display state while remembering an unresolved
 * problem across a no-attempt interval. Connection readiness and message
 * recovery are separate facts: readiness from a chat-list window, a group
 * update or a catch-up return only reaches [ConnectivityBannerState.CatchingUp].
 * The pending recovery is consumed, with a JustConnected flash, only once
 * [recovery] is [MessageRecoveryEvidence.Settled] for this reconnect. A failed
 * attempt merely hides Connecting and cannot manufacture a success transition.
 */
internal fun connectivityBannerNext(
    previous: ConnectivityBannerPresentation,
    target: ConnectivityBannerTarget,
    recovery: MessageRecoveryEvidence = MessageRecoveryEvidence.Settled,
): ConnectivityBannerPresentation =
    when (target) {
        ConnectivityBannerTarget.Offline ->
            ConnectivityBannerPresentation(ConnectivityBannerState.Offline, true, target, recovery)
        ConnectivityBannerTarget.Connecting ->
            ConnectivityBannerPresentation(ConnectivityBannerState.Connecting, true, target, recovery)
        // Without a current attempt the earlier recovery read no longer describes this connection.
        ConnectivityBannerTarget.NoAttempt ->
            previous.copy(
                displayed = ConnectivityBannerState.Hidden,
                target = target,
                recovery = recovery,
                recoveryReadFloor = null,
                recoveryReadAttempt = null,
                connectedFlashCompleted = false,
            )
        ConnectivityBannerTarget.Connected ->
            when {
                !previous.recoveryPending ->
                    previous.copy(
                        displayed = ConnectivityBannerState.Hidden,
                        target = target,
                        recovery = recovery,
                        connectedFlashCompleted = false,
                    )
                recovery == MessageRecoveryEvidence.Settled ->
                    previous.copy(
                        displayed = ConnectivityBannerState.JustConnected,
                        recoveryPending = false,
                        target = target,
                        recovery = recovery,
                        connectedFlashCompleted = false,
                    )
                else ->
                    previous.copy(
                        displayed = ConnectivityBannerState.CatchingUp,
                        target = target,
                        recovery = recovery,
                        connectedFlashCompleted = false,
                    )
            }
    }

/**
 * The first presentation for a composition. [recoveryPending] restores a reconnect that was still catching up when the
 * list left composition; its recovery is unknown until a fresh read.
 */
internal fun initialConnectivityBannerState(
    target: ConnectivityBannerTarget,
    recoveryPending: Boolean = false,
): ConnectivityBannerPresentation =
    when (target) {
        ConnectivityBannerTarget.Offline ->
            ConnectivityBannerPresentation(
                ConnectivityBannerState.Offline,
                recoveryPending = true,
                target = target,
            )
        ConnectivityBannerTarget.Connecting ->
            ConnectivityBannerPresentation(
                ConnectivityBannerState.Connecting,
                recoveryPending = true,
                target = target,
            )
        ConnectivityBannerTarget.NoAttempt,
        ConnectivityBannerTarget.Connected,
        ->
            ConnectivityBannerPresentation(
                if (recoveryPending && target == ConnectivityBannerTarget.Connected) {
                    ConnectivityBannerState.CatchingUp
                } else {
                    ConnectivityBannerState.Hidden
                },
                recoveryPending = recoveryPending,
                target = target,
                recovery = if (recoveryPending) MessageRecoveryEvidence.Unknown else MessageRecoveryEvidence.Settled,
            )
    }

// How long the success flash stays before the bar returns to normal.
internal const val CONNECTIVITY_BANNER_FLASH_MILLIS = 800L

// Relay health is a polled snapshot (the bindings expose no push stream for
// pool state). The fast cadence runs only while the signal is banner-relevant,
// steady connected operation backs off so the idle chat list is not woken
// every two seconds for a signal that changes nothing.
internal const val CONNECTIVITY_RELAY_POLL_MILLIS = 2_000L

// Accepted tradeoff of the backoff: a relay-only drop (device network still
// up) has no push source, so it is discovered by the next steady poll — up to
// one backoff late. Network-driven transitions and foreground resumes wake the
// sleep immediately through [relayPollWakeEvents].
internal const val CONNECTIVITY_RELAY_STEADY_POLL_MILLIS = 15_000L

/**
 * Picks the relay-health poll delay: fast while the banner shows a problem or
 * the relays are not connected, backed off once steady-state connected. Named
 * so the regression test can pin that steady state never uses the fast cadence.
 */
internal fun relayPollDelayMillis(
    displayed: ConnectivityBannerState,
    relaysConnected: Boolean,
): Long =
    // Catching up is message recovery over connected relays, not a transport problem.
    if (
        (displayed == ConnectivityBannerState.Hidden || displayed == ConnectivityBannerState.CatchingUp) &&
        relaysConnected
    ) {
        CONNECTIVITY_RELAY_STEADY_POLL_MILLIS
    } else {
        CONNECTIVITY_RELAY_POLL_MILLIS
    }

/**
 * Events that must cut a steady-state backoff sleep short: any state change
 * that puts the poll back on the fast cadence (network loss is pushed, banner
 * state is local), and every foreground resume — the poll is a no-op while
 * backgrounded, so a resume must not wait out a sleep started against a stale
 * pre-background snapshot.
 */
internal fun relayPollWakeEvents(
    displayedStates: Flow<ConnectivityBannerState>,
    relaysConnected: Flow<Boolean>,
    foregroundResumes: Flow<Unit>,
): Flow<Unit> =
    merge(
        combine(displayedStates, relaysConnected) { shown, connected ->
            relayPollDelayMillis(shown, connected) == CONNECTIVITY_RELAY_POLL_MILLIS
        }.filter { it }.map { },
        foregroundResumes,
    )

internal const val CHAT_LIST_INLINE_CONNECTIVITY_TAG = "chat-list-inline-connectivity"

/**
 * Owns relay fallback polling and the connectivity state machine for the
 * chat list. Hoist once per screen and pass the displayed state to the inline
 * indicator.
 */
@Composable
internal fun rememberChatListConnectivityState(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
): ConnectivityBannerState {
    val signals by appState.connectivitySignals.collectAsState()
    val activeAccountRef = appState.activeAccountRef
    val groupSync = appState.runtimeMirrors.groupSync
    val target =
        connectivityBannerTarget(
            hasValidatedInternet = signals.hasAppNetwork,
            activeAccountRef = activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            connectionState = controller.connectionState,
        )
    val foregroundEpoch = rememberConnectivityForegroundEpoch()
    val renderedPresentation =
        rememberConnectivityBannerPresentation(
            owner = controller,
            accountRef = activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            target = target,
            recoveryEvidence = { groupSync.factsFor(activeAccountRef).messageRecovery(it) },
            requestRecoveryRead = groupSync::requestRecoveryRead,
            connection = controller.connectionOwner,
            foregroundEpoch = foregroundEpoch,
        )
    SideEffect { appState.recoveryDiagnostics.recordBannerState(renderedPresentation.diagnosticTransition()) }
    // Built once per appState rather than invoking map{} directly in the composable body, which
    // would construct a new Flow on every recomposition (FlowOperatorInvokedInComposition).
    val relaysConnectedFlow = remember(appState) { appState.connectivitySignals.map { it.relaysConnected } }
    RelayConnectivityPollingEffect(
        effectOwner = controller,
        displayed = renderedPresentation.displayed,
        foregroundEpoch = foregroundEpoch,
        connectivitySignals = { appState.connectivitySignals.value },
        relaysConnectedFlow = relaysConnectedFlow,
        refreshRelayConnectivity = appState::refreshRelayConnectivity,
        revalidateConnectionReadiness = controller::revalidateConnectionReadinessOnRelaySample,
    )
    ActiveNetworkRefreshEffect(
        effectOwner = controller,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        connectivitySignals = appState.connectivitySignals,
        onAvailabilityChanged = { online -> onChatListNetworkAvailabilityChanged(controller, online) },
    )
    ConnectivityEdgeRefreshEffects(
        effectOwner = controller,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        hasValidatedInternet = signals.hasAppNetwork,
        relaysConnected = signals.relaysConnected,
        foregroundEpoch = foregroundEpoch,
        revalidateConnectionReadiness = controller::revalidateConnectionReadiness,
        revalidateOnForeground = controller::revalidateConnectionReadinessOnForeground,
        revalidateOnRelaySample = controller::revalidateConnectionReadinessOnRelaySample,
    )
    return renderedPresentation.displayed
}

/**
 * Retains the production banner transition and success-flash owner across ordinary foreground edges. When a
 * reconnect reaches readiness, it asks [requestRecoveryRead] once for a fresh MDK recovery status read and passes the
 * returned floor to [recoveryEvidence], so a read from before the reconnect cannot settle it. The owner, account and
 * runtime key the state, so another account or runtime never inherits a pending reconnect or its reads. [connection]
 * keeps a pending reconnect while the list is out of composition, so returning shows it again and requests a fresh
 * read. Its evidence epoch identifies the connection attempt, so each attempt requests its own read. Each attempt
 * shows catching up for at most 30 seconds, timed by [connection] so navigation does not restart
 * it, and then shows Connected. [connection] also records each rendered state in its diagnostics.
 */
@Composable
@Suppress("LongParameterList") // Each input is one independently owned fact.
internal fun rememberConnectivityBannerPresentation(
    owner: Any,
    accountRef: String?,
    runtimeGeneration: Int,
    target: ConnectivityBannerTarget,
    recoveryEvidence: (readFloor: Long?) -> MessageRecoveryEvidence = { MessageRecoveryEvidence.Settled },
    requestRecoveryRead: () -> Long = { 0L },
    connection: ChatListConnectionOwner? = null,
    foregroundEpoch: Int = 0,
): ConnectivityBannerPresentation {
    val recoveryKey = ChatListPendingRecovery(accountRef, runtimeGeneration)
    var presentation by
        remember(owner, accountRef, runtimeGeneration) {
            mutableStateOf(initialConnectivityBannerState(target, connection?.pendingRecovery == recoveryKey))
        }
    val attempt = connection?.state?.evidenceEpoch
    val current =
        if (presentation.recoveryReadFloor == null || presentation.recoveryReadAttempt == attempt) {
            presentation
        } else {
            presentation.copy(recoveryReadFloor = null, recoveryReadAttempt = null)
        }
    val capReached = attempt != null && connection?.catchingUpCapReached == attempt
    val recovery = if (capReached) MessageRecoveryEvidence.Settled else recoveryEvidence(current.recoveryReadFloor)
    val renderedPresentation =
        if (current.target == target && current.recovery == recovery) {
            current
        } else {
            connectivityBannerNext(current, target, recovery)
        }
    SideEffect {
        if (presentation != renderedPresentation) presentation = renderedPresentation
        connection?.pendingRecovery = recoveryKey.takeIf { renderedPresentation.recoveryPending }
    }
    LaunchedEffect(connection, target, renderedPresentation.displayed, foregroundEpoch) {
        connection?.notePresentation(renderedPresentation.displayed.diagnosticPhase())
    }
    val catchingUp = renderedPresentation.displayed == ConnectivityBannerState.CatchingUp
    LaunchedEffect(connection, attempt, catchingUp) {
        if (catchingUp) connection?.startCatchingUpCap()
    }
    val readNeeded = renderedPresentation.needsRecoveryRead
    LaunchedEffect(owner, accountRef, runtimeGeneration, readNeeded, attempt) {
        if (readNeeded && presentation.needsRecoveryRead) {
            presentation = presentation.copy(recoveryReadFloor = requestRecoveryRead(), recoveryReadAttempt = attempt)
        }
    }
    LaunchedEffect(owner, accountRef, runtimeGeneration, renderedPresentation) {
        if (renderedPresentation.displayed == ConnectivityBannerState.JustConnected) {
            delay(CONNECTIVITY_BANNER_FLASH_MILLIS)
            if (presentation == renderedPresentation) {
                presentation =
                    renderedPresentation.copy(
                        displayed = ConnectivityBannerState.Hidden,
                        connectedFlashCompleted = true,
                    )
            }
        }
    }
    return renderedPresentation
}

/**
 * All transient connectivity states render in one stable slot beside the
 * active account avatar; steady-state connected renders nothing.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun ChatListInlineConnectivityIndicator(
    state: ConnectivityBannerState,
    modifier: Modifier = Modifier,
) {
    // Retain the last visible state while fading out so icon and text do not vanish on Frame 0.
    var lastVisibleState by remember { mutableStateOf(state) }
    val renderedState = if (state != ConnectivityBannerState.Hidden) state else lastVisibleState
    if (state != ConnectivityBannerState.Hidden && lastVisibleState != state) {
        SideEffect { lastVisibleState = state }
    }
    AnimatedVisibility(
        visible = state != ConnectivityBannerState.Hidden,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.testTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier =
                Modifier
                    .padding(end = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            when (renderedState) {
                ConnectivityBannerState.Offline ->
                    Icon(
                        Icons.Default.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                ConnectivityBannerState.Connecting,
                ConnectivityBannerState.CatchingUp,
                ->
                    LoadingIndicator(modifier = Modifier.size(18.dp))
                ConnectivityBannerState.JustConnected ->
                    Icon(
                        painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                ConnectivityBannerState.Hidden -> Unit
            }
            Text(
                text =
                    when (renderedState) {
                        ConnectivityBannerState.Connecting -> stringResource(R.string.connectivity_connecting)
                        ConnectivityBannerState.CatchingUp -> stringResource(R.string.connectivity_catching_up)
                        ConnectivityBannerState.JustConnected -> stringResource(R.string.connectivity_connected)
                        ConnectivityBannerState.Offline -> stringResource(R.string.connectivity_offline)
                        ConnectivityBannerState.Hidden -> ""
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
