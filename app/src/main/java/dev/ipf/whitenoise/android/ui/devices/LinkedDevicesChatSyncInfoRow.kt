@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon

internal const val LINKED_DEVICES_CHAT_SYNC_INFO_TAG = "linked_devices.chat_sync_info_row"

/** Devices' row that opens the explanation of how chats come to take linked devices. */
internal fun LazyListScope.linkedDevicesChatSyncInfo(onShowInfo: () -> Unit) {
    item(key = "chat-sync-info") {
        SettingsGroup {
            row("chat-sync-info") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.linked_chat_sync_how),
                    onClick = onShowInfo,
                    modifier = Modifier.testTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG),
                    leading = { SettingsLeadingIcon(R.drawable.ic_info) },
                )
            }
        }
    }
}

/**
 * Shows the explanation sheet for [account] while it is open, leading with [management]'s closed-chat count, and
 * returns the action that opens it.
 */
@Composable
internal fun rememberLinkedDevicesChatSyncInfo(
    account: String,
    management: DeviceManagement,
): () -> Unit {
    var open by rememberSaveable(account) { mutableStateOf(false) }
    if (open) {
        val closed = management.devices.counts.closedToLinkedDevices ?: 0
        LinkedDevicesChatSyncInfoSheet(closed, onDismiss = { open = false })
    }
    return { open = true }
}
