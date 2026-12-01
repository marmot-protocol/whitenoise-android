@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.notificationGroupTitleCopy
import dev.ipf.whitenoise.android.ui.chats.rememberSearchChats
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
 * Shows this account's closed chats in the explanation sheet. Re-read on open because changes to chat eligibility
 * have no dedicated event. Discard the open sheet when the account or runtime changes.
 */
@Composable
internal fun rememberLinkedDevicesChatSyncInfo(
    appState: WhiteNoiseAppState,
    management: DeviceManagement,
): (() -> Unit)? {
    val devices = management.devices
    var open by rememberSaveable(devices.accountRef, appState.runtimeGeneration) { mutableStateOf(false) }
    val closed = devices.closedChats
    if (open) {
        LaunchedEffect(devices) { devices.refresh() }
        val chats = closed.orEmpty()
        val ids = remember(chats) { chats.mapTo(hashSetOf()) { it.groupIdHex } }
        val titles = rememberClosedChatTitles(appState, devices.accountRef, ids)
        LinkedDevicesChatSyncInfoSheet(
            closedChats = chats.size,
            onDismiss = { open = false },
            affectedChats = chats,
            chatTitle = titles::get,
        )
    }
    return chatSyncInfoEntry(closed?.size) { open = true }
}

/** Formats the same titles as the chat list, resolving older and archived chats outside its loaded window. */
@Composable
private fun rememberClosedChatTitles(
    appState: WhiteNoiseAppState,
    account: String,
    ids: Set<String>,
): Map<String, String> {
    val controller = appState.chatsController?.takeIf { it.boundAccountRef == account } ?: return emptyMap()
    val chats = rememberSearchChats(controller, ids)
    val copy = notificationGroupTitleCopy(appState.appContext)
    return chats.filter { it.group.groupIdHex in ids }.associate { chat ->
        chat.group.groupIdHex to chatListItemDisplayTitle(chat, appState, copy)
    }
}

/** The explanation's [open] action while MDK counts [closed] chats above zero, as Devices offers it, else null. */
internal fun chatSyncInfoEntry(
    closed: Int?,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (closed ?: 0) > 0 }
