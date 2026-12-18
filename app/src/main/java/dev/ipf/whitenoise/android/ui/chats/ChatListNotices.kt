package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.AccountHistoryNotices
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkReminder
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkRequestNotice
import dev.ipf.whitenoise.android.ui.devices.LinkedDeviceChatNotices
import dev.ipf.whitenoise.android.ui.devices.SignInAlertChatListNotice

/**
 * Shows relay and sign-in warnings, device-link requests, external-host invites, notification profile and history.
 * Search and attachment browsing hide these notices. [chatNavigation] opens chats from the Devices overlay
 * with the same return position as the visible list.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatListPersistentNotices(
    appState: WhiteNoiseAppState,
    historyNotices: AccountHistoryNotices?,
    visible: Boolean,
    sourceList: List<ChatListItem>,
    chatNavigation: ChatListNavigation,
    relayNotice: @Composable () -> Unit = {},
) {
    // Bound before the visibility check so hiding the notices for search keeps the subscription and last read.
    val externalTreeInvites = rememberPendingExternalTreeInvites(appState)
    if (!visible) return
    relayNotice()
    val hasChats = sourceList.isNotEmpty()
    SignInAlertChatListNotice(appState)
    DeviceLinkRequestNotice(appState)
    externalTreeInvites?.let { ExternalTreeInviteNotices(appState, it) }
    NotificationProfileChatListNotice(appState)
    historyNotices?.takeIf { it.notices.isNotEmpty() }?.let { owner ->
        AccountHistoryNoticeBanner(
            dismissing = owner.dismissing,
            onDismiss = { appState.launchMutation { owner.dismissAll() } },
        )
    }
    DeviceLinkReminder(appState)
    ChatsArrivingNotice(appState, hasChats)
    LinkedDeviceChatNotices(appState, hasChats) { chat -> chatNavigation.openGroupFromVisibleList(chat, null, false) }
}
