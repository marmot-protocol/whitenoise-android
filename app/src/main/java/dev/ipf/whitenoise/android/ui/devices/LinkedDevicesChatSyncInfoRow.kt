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
 * returns the action that opens it, or null while MDK counts no closed chats, so Devices offers it only then.
 */
@Composable
internal fun rememberLinkedDevicesChatSyncInfo(
    account: String,
    management: DeviceManagement,
): (() -> Unit)? {
    var open by rememberSaveable(account) { mutableStateOf(false) }
    val closed = management.devices.counts.closedToLinkedDevices
    if (open) LinkedDevicesChatSyncInfoSheet(closed ?: 0, onDismiss = { open = false })
    return chatSyncInfoEntry(closed) { open = true }
}

/** The explanation's [open] action while MDK counts [closed] chats above zero, as Devices offers it, else null. */
internal fun chatSyncInfoEntry(
    closed: Int?,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (closed ?: 0) > 0 }
