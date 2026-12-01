@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Lists every affected chat by group ID, including chats with the same display title. */
internal fun LazyListScope.closedChatReasons(
    chats: List<ChatClosedToLinkedDevicesFfi>,
    chatTitle: (String) -> String?,
) {
    items(chats, key = { chat -> chat.groupIdHex }) { chat ->
        ClosedChatReason(chatTitle(chat.groupIdHex) ?: stringResource(R.string.unknown), chat.reasonText())
    }
}

/** Reads the title and reason together in TalkBack without presenting a row as an action. */
@Composable
private fun ClosedChatReason(
    title: String,
    @StringRes reason: Int,
) {
    Column(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(reason),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Uses the activation detail only when chat support is off. Relay and slot issues have their own copy. */
@StringRes
private fun ChatClosedToLinkedDevicesFfi.reasonText(): Int =
    when (reason) {
        ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS -> R.string.group_relays_empty
        ChatClosedToLinkedDevicesReasonFfi.DEVICE_LIMIT_REACHED -> R.string.group_account_devices_limit
        ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF ->
            when (activation) {
                AccountDevicesActivationFfi.ELIGIBLE, AccountDevicesActivationFfi.NOT_ADMIN -> R.string.linked_chat_sync_admin_title
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE -> R.string.group_account_devices_members_need_update
                AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT -> R.string.group_account_devices_need_replacement
                AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED -> R.string.group_account_devices_limit
                AccountDevicesActivationFfi.LEGACY_GROUP, AccountDevicesActivationFfi.ALREADY_ENABLED -> R.string.group_account_devices_legacy
            }
    }
