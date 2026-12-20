package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ChatListConnectionState
import dev.ipf.whitenoise.android.state.ConnectivityBannerTransition
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Banner states. Steady-state connected renders nothing — transient only. [CatchingUp] follows a reconnect while
 * MDK has not yet confirmed that message recovery finished; only that confirmation earns [JustConnected].
 */
internal enum class ConnectivityBannerState { Hidden, Offline, Connecting, CatchingUp, JustConnected }

/** Maps rendered status to a closed diagnostic label without user-controlled display text. */
internal fun ConnectivityBannerState.diagnosticPhase(): PerformancePhase =
    when (this) {
        ConnectivityBannerState.Hidden -> PerformancePhase.CONNECTION_BANNER_HIDDEN
        ConnectivityBannerState.Offline -> PerformancePhase.CONNECTION_BANNER_OFFLINE
        ConnectivityBannerState.Connecting -> PerformancePhase.CONNECTION_BANNER_CONNECTING
        ConnectivityBannerState.CatchingUp -> PerformancePhase.CONNECTION_BANNER_CATCHING_UP
        ConnectivityBannerState.JustConnected -> PerformancePhase.CONNECTION_BANNER_CONNECTED
    }

internal enum class ConnectivityBannerTarget { Offline, NoAttempt, Connecting, Updating, Connected }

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
    val sawDisconnectedBanner: Boolean = recoveryPending,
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

/**
 * Raw target from independent OS network facts, observed relay connectivity, and active-account
 * catch-up state. Confirmed no-internet immediately yields [ConnectivityBannerTarget.Offline];
 * confirmed relay outages yield [ConnectivityBannerTarget.Connecting] even when a catch-up attempt
 * failed or fell back to Validating/Idle; connected catch-up attempts progress immediately to
 * [ConnectivityBannerTarget.Updating].
 */
internal fun connectivityBannerTarget(
    signals: ConnectivitySignals,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    connectionState: ChatListConnectionState,
): ConnectivityBannerTarget =
    when {
        activeAccountRef == null -> ConnectivityBannerTarget.NoAttempt
        signals.hasConfirmedNoInternet -> ConnectivityBannerTarget.Offline
        signals.relaysConfirmedDisconnected -> ConnectivityBannerTarget.Connecting
        connectionState.accountRef != activeAccountRef ||
            connectionState.runtimeGeneration != runtimeGeneration -> ConnectivityBannerTarget.NoAttempt
        connectionState.phase == ChatListConnectionPhase.Validating -> ConnectivityBannerTarget.NoAttempt
        connectionState.phase == ChatListConnectionPhase.Attempting ->
            if (signals.relaysConfirmedConnected && !connectionState.catchUpBackoffPending) {
                ConnectivityBannerTarget.Updating
            } else {
                ConnectivityBannerTarget.Connecting
            }
        connectionState.phase == ChatListConnectionPhase.Ready -> ConnectivityBannerTarget.Connected
        else -> ConnectivityBannerTarget.NoAttempt
    }

/** Compatibility overload for tests that supply only route availability and connection phase. */
internal fun connectivityBannerTarget(
    hasValidatedInternet: Boolean,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    connectionState: ChatListConnectionState,
): ConnectivityBannerTarget =
    connectivityBannerTarget(
        signals =
            ConnectivitySignals(
                hasValidatedInternet = hasValidatedInternet,
                hasActiveNetwork = hasValidatedInternet,
            ),
        activeAccountRef = activeAccountRef,
        runtimeGeneration = runtimeGeneration,
        connectionState = connectionState,
    )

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
 * usable-route availability, not OS internet validation. Without a usable route,
 * no relays are connected, whatever a stale health snapshot claims.
 */
internal fun relaysConnectedOnNetworkChange(
    isOnline: Boolean,
    cached: Boolean,
): Boolean = isOnline && cached

/**
 * Shapes the raw target into display state while remembering an unresolved
 * problem across a no-attempt interval. Connection readiness and message
 * recovery are separate facts: readiness only reaches [ConnectivityBannerState.CatchingUp]
 * until [recovery] is [MessageRecoveryEvidence.Settled] for this reconnect.
 */
internal fun connectivityBannerNext(
    previous: ConnectivityBannerPresentation,
    target: ConnectivityBannerTarget,
    recovery: MessageRecoveryEvidence = MessageRecoveryEvidence.Settled,
): ConnectivityBannerPresentation =
    when (target) {
        ConnectivityBannerTarget.Offline ->
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.Offline,
                recoveryPending = true,
                target = target,
                recovery = recovery,
                sawDisconnectedBanner = true,
            )
        ConnectivityBannerTarget.Connecting ->
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.Connecting,
                recoveryPending = true,
                target = target,
                recovery = recovery,
                sawDisconnectedBanner = true,
            )
        ConnectivityBannerTarget.Updating ->
            ConnectivityBannerPresentation(
                displayed = ConnectivityBannerState.CatchingUp,
                recoveryPending = true,
                target = target,
                recovery = recovery,
                sawDisconnectedBanner = previous.sawDisconnectedBanner,
            )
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
        ConnectivityBannerTarget.Connected -> connectedBannerNext(previous, recovery)
    }

/** Resolves the connected target into Hidden, CatchingUp, or a one-time JustConnected flash. */
private fun connectedBannerNext(
    previous: ConnectivityBannerPresentation,
    recovery: MessageRecoveryEvidence,
): ConnectivityBannerPresentation =
    when {
        !previous.recoveryPending ->
            previous.copy(
                displayed = ConnectivityBannerState.Hidden,
                target = ConnectivityBannerTarget.Connected,
                recovery = recovery,
                connectedFlashCompleted = false,
                sawDisconnectedBanner = false,
            )
        recovery == MessageRecoveryEvidence.Settled ->
            previous.copy(
                displayed =
                    if (previous.sawDisconnectedBanner) {
                        ConnectivityBannerState.JustConnected
                    } else {
                        ConnectivityBannerState.Hidden
                    },
                recoveryPending = false,
                target = ConnectivityBannerTarget.Connected,
                recovery = recovery,
                connectedFlashCompleted = false,
                sawDisconnectedBanner = false,
            )
        else ->
            previous.copy(
                displayed = ConnectivityBannerState.CatchingUp,
                target = ConnectivityBannerTarget.Connected,
                recovery = recovery,
                connectedFlashCompleted = false,
            )
    }

/**
 * The first presentation for a composition. [recoveryPending] restores a reconnect that was still catching up when the
 * list left composition; [sawDisconnectedBanner] preserves whether an Offline/Connecting state was shown so leaving
 * and returning during Updating cannot manufacture a false Connected flash.
 */
internal fun initialConnectivityBannerState(
    target: ConnectivityBannerTarget,
    recoveryPending: Boolean = false,
    sawDisconnectedBanner: Boolean = recoveryPending,
): ConnectivityBannerPresentation =
    when (target) {
        ConnectivityBannerTarget.Offline ->
            ConnectivityBannerPresentation(
                ConnectivityBannerState.Offline,
                recoveryPending = true,
                target = target,
                sawDisconnectedBanner = true,
            )
        ConnectivityBannerTarget.Connecting ->
            ConnectivityBannerPresentation(
                ConnectivityBannerState.Connecting,
                recoveryPending = true,
                target = target,
                sawDisconnectedBanner = true,
            )
        ConnectivityBannerTarget.Updating ->
            ConnectivityBannerPresentation(
                ConnectivityBannerState.CatchingUp,
                recoveryPending = true,
                target = target,
                recovery = MessageRecoveryEvidence.Unknown,
                sawDisconnectedBanner = sawDisconnectedBanner,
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
                sawDisconnectedBanner = sawDisconnectedBanner,
            )
    }

// How long the success flash stays before the bar returns to normal.
internal const val CONNECTIVITY_BANNER_FLASH_MILLIS = 800L

// Fast cadence runs while disconnected or actively recovering so relay recovery
// progresses promptly even for group-only relays not pushed by subscribeRelayLiveness.
internal const val CONNECTIVITY_RELAY_POLL_MILLIS = 1_000L

// Steady fallback cadence for group-only relay drops (configured relay drops are
// pushed immediately via subscribeRelayLiveness). Stopped completely on ON_STOP.
internal const val CONNECTIVITY_RELAY_STEADY_POLL_MILLIS = 5_000L

/**
 * Picks the relay-health poll delay: fast while the banner shows a problem,
 * catching up, or the relays are not connected; backed off once steady-state
 * hidden and connected.
 */
internal fun relayPollDelayMillis(
    displayed: ConnectivityBannerState,
    relaysConnected: Boolean,
): Long =
    if (displayed == ConnectivityBannerState.Hidden && relaysConnected) {
        CONNECTIVITY_RELAY_STEADY_POLL_MILLIS
    } else {
        CONNECTIVITY_RELAY_POLL_MILLIS
    }

/**
 * Events that must cut a steady-state backoff sleep short: any state change
 * that puts the poll back on the fast cadence, runtime relay/recovery events,
 * and every foreground resume — the poll is a no-op while backgrounded, so a
 * resume must not wait out a sleep started against a stale pre-background snapshot.
 */
internal fun relayPollWakeEvents(
    displayedStates: Flow<ConnectivityBannerState>,
    relaysConnected: Flow<Boolean>,
    foregroundResumes: Flow<Unit>,
    externalWakes: Flow<Unit> = emptyFlow(),
): Flow<Unit> =
    merge(
        combine(displayedStates, relaysConnected) { shown, connected ->
            relayPollDelayMillis(shown, connected) == CONNECTIVITY_RELAY_POLL_MILLIS
        }.filter { it }.map { },
        foregroundResumes,
        externalWakes,
    )
