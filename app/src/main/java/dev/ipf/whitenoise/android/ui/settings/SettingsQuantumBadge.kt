@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceSecuritySignals
import dev.ipf.whitenoise.android.state.QuantumSafeReadiness
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.affectsDeviceSecurityStatus
import dev.ipf.whitenoise.android.state.fetchDeviceSecurityStatus
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.HoldClaim
import dev.ipf.whitenoise.android.ui.common.claimsHold
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted
import dev.ipf.whitenoise.android.ui.theme.statusColors
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal const val SETTINGS_QUANTUM_READY_BADGE_TAG = "settings.quantum_ready_badge"
private const val QUANTUM_BADGE_SURFACE_ALPHA = 0.14f
private val QUANTUM_BADGE_SIZE = 28.dp
private val QUANTUM_BADGE_ICON_SIZE = 18.dp

/**
 * Observes MDK's [DeviceSecurityStatusFfi] for the active account while started, serializing all signal
 * and event-stream triggers through one conflated refresh loop so older reads cannot overwrite newer ones.
 */
@Composable
internal fun rememberQuantumSafeReady(
    appState: WhiteNoiseAppState,
    activeAccountRef: String?,
): Boolean {
    val runtimeGeneration = appState.runtimeGeneration
    var ready by remember(activeAccountRef, runtimeGeneration) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(activeAccountRef, runtimeGeneration, lifecycle) {
        if (activeAccountRef == null) {
            ready = false
            return@LaunchedEffect
        }
        collectSerializedQuantumSafeReadiness(
            lifecycle = lifecycle,
            signalFlow = DeviceSecuritySignals.revision,
            followEvents = { onEvent ->
                appState.followEventsWhileStarted(
                    lifecycle = lifecycle,
                    matches = { event -> event.affectsDeviceSecurityStatus(activeAccountRef) },
                ) { nextEvent ->
                    onEvent()
                    if (nextEvent != null) {
                        while (nextEvent() != null) {
                            onEvent()
                        }
                    }
                }
            },
            fetchStatus = { appState.fetchDeviceSecurityStatus(activeAccountRef) },
            onStatus = { status -> ready = QuantumSafeReadiness.isReady(status) },
        )
    }
    return ready
}

/**
 * Serializes every readiness trigger through a single conflated channel scoped to [Lifecycle.State.STARTED]
 * so overlapping signal and event-stream refreshes never race or publish stale readiness.
 */
internal suspend fun collectSerializedQuantumSafeReadiness(
    lifecycle: Lifecycle,
    signalFlow: Flow<Long>,
    followEvents: suspend (onTrigger: () -> Unit) -> Unit,
    fetchStatus: suspend () -> DeviceSecurityStatusFfi?,
    onStatus: (DeviceSecurityStatusFfi) -> Unit,
) {
    coroutineScope {
        val triggers = Channel<Unit>(Channel.CONFLATED)
        launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                triggers.trySend(Unit)
                coroutineScope {
                    launch {
                        signalFlow.drop(1).collect { triggers.trySend(Unit) }
                    }
                    for (ignored in triggers) {
                        val status = fetchStatus()
                        if (status != null) onStatus(status)
                    }
                }
            }
        }
        followEvents { triggers.trySend(Unit) }
    }
}

/** Builds the Settings home profile header state while keeping query edits off cold identity helpers. */
@Composable
internal fun rememberSettingsHomeAccount(
    appState: WhiteNoiseAppState,
    activeAccount: AccountSummaryFfi?,
    configuration: Configuration,
): SettingsHomeAccount? {
    val activeAccountRef = activeAccount?.let { appState.activeAccountRef }
    val quantumSafeReady = rememberQuantumSafeReady(appState, activeAccountRef)
    return remember(
        activeAccount,
        appState.runtimeGeneration,
        appState.profileRevisionForCompose,
        configuration,
        quantumSafeReady,
    ) {
        activeAccount?.let { account ->
            SettingsHomeAccount(
                title = appState.displayName(account.accountIdHex),
                subtitle = appState.shortNpub(account.accountIdHex),
                seed = account.accountIdHex,
                pictureUrl = appState.avatarUrl(account.accountIdHex),
                npub = appState.npubForDisplay(account.accountIdHex),
                quantumSafeReady = quantumSafeReady,
            )
        }
    }
}

/** Tappable quantum-safe readiness indicator shown beside the profile row QR glyph. */
@Composable
internal fun QuantumSafeReadyBadge(
    onClick: () -> Unit,
    holdClaim: HoldClaim? = null,
) {
    val readyLabel = stringResource(R.string.quantum_safe_ready)
    val explanation = stringResource(R.string.explanation_settings_quantum_safe_badge)
    val accent = MaterialTheme.statusColors.success
    val claimModifier = holdClaim?.let { Modifier.claimsHold(it) } ?: Modifier
    IconButton(
        onClick = onClick,
        modifier =
            claimModifier
                .testTag(SETTINGS_QUANTUM_READY_BADGE_TAG)
                .explainOnLongPress(Explanation(readyLabel, explanation)),
    ) {
        Surface(
            color = accent.copy(alpha = QUANTUM_BADGE_SURFACE_ALPHA),
            shape = CircleShape,
            modifier = Modifier.size(QUANTUM_BADGE_SIZE),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(R.drawable.ic_verified_user),
                    contentDescription = readyLabel,
                    tint = accent,
                    modifier = Modifier.size(QUANTUM_BADGE_ICON_SIZE),
                )
            }
        }
    }
}

/** Explains the profile row's quantum-safe readiness indicator when tapped. */
@Composable
internal fun QuantumSafeReadyDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                painter = painterResource(R.drawable.ic_verified_user),
                contentDescription = null,
                tint = MaterialTheme.statusColors.success,
            )
        },
        title = { Text(stringResource(R.string.quantum_safe_ready)) },
        text = { Text(stringResource(R.string.quantum_safe_ready_details)) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ok))
            }
        },
    )
}
