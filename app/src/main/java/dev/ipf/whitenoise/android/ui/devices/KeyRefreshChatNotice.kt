package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.affectsDeviceSecurityStatus
import dev.ipf.whitenoise.android.state.peerKeyOwner

/** Re-read on entry, resume and stream recovery. Keep a known warning until MDK clears it for this owner. */
@Suppress("FunctionNaming")
@Composable
internal fun KeyRefreshChatNotice(
    appState: WhiteNoiseAppState,
    account: String,
    onDevices: () -> Unit,
) {
    val owner = appState.peerKeyOwner(account) ?: return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var overdue by remember(appState, owner) { mutableStateOf(false) }
    LaunchedEffect(appState, owner, lifecycle) {
        appState.followEventsWhileStarted(lifecycle, matches = { it.affectsDeviceSecurityStatus(account) }) { next ->
            observeKeyRefresh(
                currentOwner = { appState.peerKeyOwner(account) == owner },
                read = { appState.marmotIo { keyPackageRefreshOverdue(account) } },
                next = next,
                publish = { overdue = it },
            )
        }
    }
    if (overdue) {
        KeyRefreshBanner { if (appState.peerKeyOwner(account) == owner) onDevices() }
    }
}

/** Subscribe before reading. A failed read propagates to the lifecycle retry loop without clearing a warning. */
internal suspend fun observeKeyRefresh(
    currentOwner: () -> Boolean,
    read: suspend () -> Boolean,
    next: (suspend () -> MarmotEventFfi?)?,
    publish: (Boolean) -> Unit,
) {
    do {
        val current = read()
        if (!currentOwner()) return
        publish(current)
    } while (next?.invoke() != null)
}

/** Opens the same Devices window as the other linked-device notices, even on an empty chat list. */
@Suppress("FunctionNaming")
@Composable
internal fun KeyRefreshBanner(onDevices: () -> Unit) {
    DeviceLinkNoticeBanner(
        text = stringResource(R.string.key_refresh_overdue_title),
        detail = stringResource(R.string.key_refresh_overdue_detail),
        icon = R.drawable.ic_warning,
        announce = true,
        modifier = Modifier.testTag("devices.key_refresh_notice"),
    ) {
        TextButton(onClick = onDevices) { Text(stringResource(R.string.key_refresh_open_devices)) }
    }
}
