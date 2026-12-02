@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon

internal const val LINKED_DEVICES_CHAT_SYNC_INFO_TAG = "linked_devices.chat_sync_info_row"

/** Opens the list of chats MarmotKit says cannot sync to linked devices. */
internal fun LazyListScope.linkedDevicesChatSyncInfo(
    closedChats: Int,
    onShowInfo: () -> Unit,
) {
    item(key = "chat-sync-info") {
        SettingsGroup {
            row("chat-sync-info") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.linked_chat_sync_title_not_syncing),
                    subtitle = pluralStringResource(R.plurals.linked_chat_sync_closed_count, closedChats, closedChats),
                    onClick = onShowInfo,
                    modifier = Modifier.testTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                )
            }
        }
    }
}

/** Offers the status page only when MarmotKit reported at least one closed chat. */
internal fun chatSyncInfoEntry(
    closed: Int?,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (closed ?: 0) > 0 }
