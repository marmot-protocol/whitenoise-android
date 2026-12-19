package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListConnectionOwner
import dev.ipf.whitenoise.android.state.ChatListPendingRecovery
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.messageRecovery
import dev.ipf.whitenoise.android.state.wakeDisconnectedRelaysForForeground
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.CloudOff
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

internal const val CHAT_LIST_INLINE_CONNECTIVITY_TAG = "chat-list-inline-connectivity"

/**
 * Owns relay liveness push acceleration, fallback polling, and the connectivity
 * state machine for the chat list. Hoist once per screen and pass the displayed
 * state to the inline indicator.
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
            signals = signals,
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
    ChatListConnectivityEffects(
        appState = appState,
        controller = controller,
        activeAccountRef = activeAccountRef,
        signals = signals,
        displayed = renderedPresentation.displayed,
        foregroundEpoch = foregroundEpoch,
    )
    return renderedPresentation.displayed
}

/** Wires the screen-scoped relay liveness, polling, network refresh, and follow-up effects. */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Wires each screen-scoped connectivity side effect once.
private fun ChatListConnectivityEffects(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    activeAccountRef: String?,
    signals: ConnectivitySignals,
    displayed: ConnectivityBannerState,
    foregroundEpoch: Int,
) {
    val groupSync = appState.runtimeMirrors.groupSync
    // Built once per appState rather than invoking map{} directly in the composable body, which
    // would construct a new Flow on every recomposition (FlowOperatorInvokedInComposition).
    val relaysConnectedFlow = remember(appState) { appState.connectivitySignals.map { it.relaysConnected } }
    val runtimeRelayWakeFlow = remember(groupSync) { groupSync.relayEvents.drop(1).map { } }
    val onConfirmedRelayDrop: () -> Unit = {
        if (appState.connectivitySignals.value.relaysConfirmedDisconnected) {
            controller.connectionOwner.onRelaysDisconnected()
        }
    }
    RelayLivenessPushEffect(
        appState = appState,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        onRelayLivenessChanged = appState::refreshRelayConnectivity,
    )
    RelayConnectivityPollingEffect(
        effectOwner = controller,
        displayed = displayed,
        foregroundEpoch = foregroundEpoch,
        connectivitySignals = { appState.connectivitySignals.value },
        relaysConnectedFlow = relaysConnectedFlow,
        refreshRelayConnectivity = appState::refreshRelayConnectivity,
        revalidateConnectionReadiness = onConfirmedRelayDrop,
        externalWakes = runtimeRelayWakeFlow,
    )
    ActiveNetworkRefreshEffect(
        effectOwner = controller,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        connectivitySignals = appState.connectivitySignals,
        onAvailabilityChanged = { online ->
            if (online) appState.wakeDisconnectedRelaysForForeground()
            onChatListNetworkAvailabilityChanged(controller, online)
        },
    )
    RelayConnectedFollowUpEffect(
        effectOwner = controller,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        connectivitySignals = appState.connectivitySignals,
        onRelaysConnected = controller.connectionOwner::onRelaysConnected,
        onRelaysDisconnected = controller.connectionOwner::onRelaysDisconnected,
    )
    ConnectivityEdgeRefreshEffects(
        effectOwner = controller,
        activeAccountRef = activeAccountRef,
        runtimeGeneration = appState.runtimeGeneration,
        hasValidatedInternet = !signals.hasConfirmedNoInternet,
        relaysConnected = !signals.relaysConfirmedDisconnected,
        foregroundEpoch = foregroundEpoch,
        revalidateConnectionReadiness = controller::revalidateConnectionReadiness,
        revalidateOnForeground = {
            if (!appState.connectivitySignals.value.relaysConfirmedConnected) {
                appState.wakeDisconnectedRelaysForForeground()
            }
            controller.revalidateConnectionReadinessOnForeground()
        },
        revalidateOnRelaySample = onConfirmedRelayDrop,
    )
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
    var presentation by
        remember(owner, accountRef, runtimeGeneration) {
            mutableStateOf(initialBannerPresentation(target, connection, accountRef, runtimeGeneration))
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
        connection?.pendingRecovery = pendingRecoveryFor(renderedPresentation, accountRef, runtimeGeneration)
    }
    LaunchedEffect(connection, target, renderedPresentation.displayed, foregroundEpoch) {
        connection?.notePresentation(renderedPresentation.displayed.diagnosticPhase())
    }
    val awaitingSettlement =
        renderedPresentation.displayed == ConnectivityBannerState.CatchingUp &&
            target == ConnectivityBannerTarget.Connected
    LaunchedEffect(connection, attempt, awaitingSettlement) {
        if (awaitingSettlement) connection?.startCatchingUpCap()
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

/** Restores any matching persisted pending-recovery state for a fresh chat-list composition. */
private fun initialBannerPresentation(
    target: ConnectivityBannerTarget,
    connection: ChatListConnectionOwner?,
    accountRef: String?,
    runtimeGeneration: Int,
): ConnectivityBannerPresentation {
    val pending = connection?.pendingRecovery?.takeIf { it.matches(accountRef, runtimeGeneration) }
    return initialConnectivityBannerState(
        target = target,
        recoveryPending = pending != null,
        sawDisconnectedBanner = pending?.sawDisconnectedBanner == true,
    )
}

/** Persists pending recovery and whether Offline/Connecting was actually shown across navigation. */
private fun pendingRecoveryFor(
    presentation: ConnectivityBannerPresentation,
    accountRef: String?,
    runtimeGeneration: Int,
): ChatListPendingRecovery? =
    ChatListPendingRecovery(
        accountRef = accountRef,
        runtimeGeneration = runtimeGeneration,
        sawDisconnectedBanner = presentation.sawDisconnectedBanner,
    ).takeIf { presentation.recoveryPending }

private val INLINE_CONNECTIVITY_MIN_LABELED_WIDTH = 56.dp
private val INLINE_CONNECTIVITY_ICON_GAP = 6.dp

/**
 * All transient connectivity states render in one stable slot beside the
 * active account avatar; steady-state connected renders nothing.
 * When narrow widths leave too little room for readable text (for example three
 * quick-switch avatars at 200% font scale), the indicator collapses cleanly to
 * its glyph while keeping the full accessible label.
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
        if (renderedState == ConnectivityBannerState.Hidden) return@AnimatedVisibility
        val label = connectivityIndicatorLabelRes(renderedState)?.let { stringResource(it) }.orEmpty()
        val labelColor = connectivityIndicatorLabelColor(renderedState)
        BoxWithConstraints(modifier = Modifier.padding(end = 8.dp)) {
            val showLabel = maxWidth >= INLINE_CONNECTIVITY_MIN_LABELED_WIDTH
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(INLINE_CONNECTIVITY_ICON_GAP),
                modifier =
                    Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                        if (!showLabel && label.isNotEmpty()) contentDescription = label
                    },
            ) {
                ConnectivityIndicatorGlyph(renderedState)
                if (showLabel) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        color = labelColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Resolves the localized label resource for a visible connectivity state. */
private fun connectivityIndicatorLabelRes(state: ConnectivityBannerState): Int? =
    when (state) {
        ConnectivityBannerState.Connecting -> R.string.connectivity_connecting
        ConnectivityBannerState.CatchingUp -> R.string.connectivity_catching_up
        ConnectivityBannerState.JustConnected -> R.string.connectivity_connected
        ConnectivityBannerState.Offline -> R.string.connectivity_offline
        ConnectivityBannerState.Hidden -> null
    }

/** Resolves the semantic text tint distinguishing Connecting from CatchingUp/Connected. */
@Composable
private fun connectivityIndicatorLabelColor(state: ConnectivityBannerState) =
    when (state) {
        ConnectivityBannerState.CatchingUp,
        ConnectivityBannerState.JustConnected,
        -> MaterialTheme.colorScheme.primary
        ConnectivityBannerState.Offline,
        ConnectivityBannerState.Connecting,
        ConnectivityBannerState.Hidden,
        -> MaterialTheme.colorScheme.onSurfaceVariant
    }

/** Renders the icon or expressive loading glyph for a visible connectivity state. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming")
@Composable
private fun ConnectivityIndicatorGlyph(state: ConnectivityBannerState) {
    when (state) {
        ConnectivityBannerState.Offline ->
            Icon(
                Icons.Default.CloudOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(16.dp),
            )
        ConnectivityBannerState.Connecting ->
            LoadingIndicator(
                modifier = Modifier.size(18.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        ConnectivityBannerState.CatchingUp ->
            LoadingIndicator(
                modifier = Modifier.size(18.dp),
                color = MaterialTheme.colorScheme.primary,
            )
        ConnectivityBannerState.JustConnected ->
            Icon(
                painterResource(R.drawable.ic_check),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        ConnectivityBannerState.Hidden -> Unit
    }
}
