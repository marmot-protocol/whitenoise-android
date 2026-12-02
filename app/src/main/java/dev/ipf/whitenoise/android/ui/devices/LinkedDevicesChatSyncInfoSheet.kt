@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val LINKED_CHAT_SYNC_INFO_TAG = "linked_devices.chat_sync_info"

/**
 * Explains, without protocol words, why older chats may be missing on a linked device and how a chat starts taking
 * linked devices. [closedChats] is MDK's count of this device's chats that cannot add linked devices yet, which is
 * said first when there are any. Opened from the chat list's linked-device notices and from Devices.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkedDevicesChatSyncInfoSheet(
    closedChats: Int,
    onDismiss: () -> Unit,
    affectedChats: List<ChatClosedToLinkedDevicesFfi> = emptyList(),
    chatTitle: (String) -> String? = { null },
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(LINKED_CHAT_SYNC_INFO_TAG)) {
        LinkedDevicesChatSyncInfo(closedChats, onDismiss, affectedChats, chatTitle)
    }
}

/** Shows the count and any known affected chats above the general explanation of how chats sync. */
@Composable
internal fun ColumnScope.LinkedDevicesChatSyncInfo(
    closedChats: Int,
    onDismiss: () -> Unit,
    affectedChats: List<ChatClosedToLinkedDevicesFfi> = emptyList(),
    chatTitle: (String) -> String? = { null },
) {
    val title = if (closedChats > 0) R.string.linked_chat_sync_title_not_syncing else R.string.linked_chat_sync_title
    WhiteNoiseSheetHeader(stringResource(title), onClose = onDismiss)
    WhiteNoiseLazyColumn(
        modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
        contentPadding =
            PaddingValues(
                start = WhiteNoiseSpacing.Section,
                end = WhiteNoiseSpacing.Section,
                bottom = WhiteNoiseSpacing.Section,
            ),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
    ) {
        if (closedChats > 0) {
            item(key = "closed-count") {
                Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd)) {
                    Icon(
                        painterResource(R.drawable.ic_devices),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(ReasonIconSize),
                    )
                    Text(
                        pluralStringResource(R.plurals.linked_chat_sync_closed_count, closedChats, closedChats),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
        }
        closedChatReasons(affectedChats, chatTitle)
        item(key = "how-it-works") {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section)) {
                Text(
                    stringResource(R.string.linked_chat_sync_how),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { heading() },
                )
                Reason(
                    R.drawable.ic_system_update,
                    R.string.linked_chat_sync_update_title,
                    R.string.linked_chat_sync_update_detail,
                )
                Reason(
                    R.drawable.ic_admin_panel_settings,
                    R.string.linked_chat_sync_admin_title,
                    R.string.linked_chat_sync_admin_detail,
                )
                Reason(R.drawable.ic_chat, R.string.linked_chat_sync_new_title, R.string.linked_chat_sync_new_detail)
            }
        }
    }
}

/** One reason: an icon beside its short title and the sentence that explains it, read together. */
@Composable
private fun Reason(
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes detail: Int,
) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(ReasonIconSize),
        )
        Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(detail),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val ReasonIconSize = 24.dp
