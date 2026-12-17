@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.LinkedDeviceNotices
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isJoiningChats
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.chats.rememberAwaitingChatCount
import dev.ipf.whitenoise.android.ui.group.disappearingPluralQuantity

internal const val LINKED_CHATS_ADDING_TAG = "linked_devices.adding_chats"
internal const val LINKED_CHATS_ADDING_DEVICES_TAG = "linked_devices.adding_chats.devices"
internal const val LINKED_CHATS_MISSING_TAG = "linked_devices.missing_chats"
internal const val LINKED_CHATS_MISSING_WHY_TAG = "linked_devices.missing_chats.why"
internal const val LINKED_CHATS_MISSING_DISMISS_TAG = "linked_devices.missing_chats.dismiss"

/** The one chat-list notice about chats moving between this account's linked devices, besides joining progress. */
internal sealed interface LinkedDeviceChatNotice {
    /** This device is adding a newly linked device to its chats; MDK's count of how far it has got. */
    data class AddingToChats(
        val progress: LinkChatProgressFfi,
    ) : LinkedDeviceChatNotice

    /** This device was linked. [closed] is the approving device's inventory count when it arrived. */
    data class MissingOlderChats(
        val closed: UInt?,
    ) : LinkedDeviceChatNotice
}

/**
 * The notice MDK's link [snapshot] calls for, or null. This device's own joining progress, or a link still [awaiting]
 * its first count, has its own notice, so nothing shows beside it. Otherwise progress adding another device to this
 * device's chats comes first. The linked device can then explain missing chats until the user dismisses it for
 * this link ([postLinkDismissed]), including when all of the approving device's chats stayed behind.
 */
internal fun linkedDeviceChatNotice(
    snapshot: DeviceLinkSnapshotFfi?,
    hasChats: Boolean,
    awaiting: Boolean,
    postLinkDismissed: Boolean,
): LinkedDeviceChatNotice? {
    val active = snapshot?.chatProgress.orEmpty().filter { it.isJoiningChats() }
    val adding = active.firstOrNull()
    return when {
        snapshot == null || awaiting || active.any { it.onNewDevice } -> null
        adding != null -> LinkedDeviceChatNotice.AddingToChats(adding)
        postLinkDismissed -> null
        else -> snapshot.missingOlderChats(hasChats)
    }
}

/** A linked device with an empty list can explain it if MDK's own link report has a positive closed count. */
private fun DeviceLinkSnapshotFfi?.missingOlderChats(hasChats: Boolean): LinkedDeviceChatNotice.MissingOlderChats? {
    if (this?.newDevice !is NewDeviceLinkStateFfi.Linked) return null
    val closed = chatProgress.firstOrNull { it.onNewDevice }?.closed?.takeIf { it > 0u }
    return if (hasChats || closed != null) LinkedDeviceChatNotice.MissingOlderChats(closed) else null
}

/**
 * Shows the chat list's [linkedDeviceChatNotice] for the active profile. Devices opens the device list over the app,
 * Why? explains which chats reach linked devices, and Dismiss puts the missing-chats notice away for this link.
 */
@Composable
internal fun LinkedDeviceChatNotices(
    appState: WhiteNoiseAppState,
    hasChats: Boolean,
    onOpenChat: (ChatListItem) -> Unit,
) {
    val account = appState.activeAccountRef?.takeIf { linkedDevicesAvailable() } ?: return
    AccountLinkedDeviceChatNotices(appState, account, hasChats, onOpenChat)
}

/** The notices for [account], the active profile. */
@Composable
private fun AccountLinkedDeviceChatNotices(
    appState: WhiteNoiseAppState,
    account: String,
    hasChats: Boolean,
    onOpenChat: (ChatListItem) -> Unit,
) {
    val links = appState.deviceLinkRequests
    val snapshot = links.snapshots[account]
    val awaiting = rememberAwaitingChatCount(links.linkedAwaitingCount[account])
    val store = remember { LinkedDeviceNotices.shared(appState.appContext) }
    val canExplainMissingChats = snapshot.missingOlderChats(hasChats) != null
    val slot = rememberThisDeviceSlot(appState, account, enabled = canExplainMissingChats)
    // Until this device's slot is read, the notice cannot know whether it was dismissed, so it waits.
    val dismissed = slot == null || store.postLinkNoticeDismissed(account, slot)
    val notice = linkedDeviceChatNotice(snapshot, hasChats, awaiting, dismissed)
    var infoOpen by rememberSaveable(account) { mutableStateOf(false) }
    var devicesOpen by rememberSaveable(account) { mutableStateOf(false) }
    // The count is read for the notice on screen and for an open explanation, which outlives the notice, and again
    // when the notice changes kind or this device allows linked devices in a chat.
    val reread = notice?.let { it::class } to store.chatsOpened
    val closedHere = rememberClosedChats(appState, account, reread, enabled = notice != null || infoOpen)
    KeyRefreshChatNotice(appState, account, onDevices = { devicesOpen = true })
    when (notice) {
        is LinkedDeviceChatNotice.AddingToChats ->
            AddingToChatsBanner(notice.progress, closedHere, onDevices = { devicesOpen = true })
        is LinkedDeviceChatNotice.MissingOlderChats ->
            MissingOlderChatsBanner(
                closed = notice.closed,
                onWhy = { infoOpen = true },
                onDismiss = { slot?.let { store.dismissPostLinkNotice(account, it) } },
            )
        null -> Unit
    }
    // Opened from a notice, these stay open when it goes away, as when the new device finishes joining.
    if (infoOpen) LinkedDevicesChatSyncInfoSheet(closedHere ?: 0, onDismiss = { infoOpen = false })
    if (devicesOpen) DeviceLinkDevicesWindow(appState, onClose = { devicesOpen = false }, onOpenChat = onOpenChat)
}

/** Adding to chats with MDK's count, and why to keep the app open or how many chats cannot take the new device. */
@Composable
internal fun AddingToChatsBanner(
    progress: LinkChatProgressFfi,
    closedChats: Int?,
    onDevices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val detail =
        if (closedChats != null && closedChats > 0) {
            pluralStringResource(R.plurals.linked_chats_adding_closed, closedChats, closedChats)
        } else {
            stringResource(R.string.linked_chats_adding_keep_open)
        }
    DeviceLinkNoticeBanner(
        text = linkChatProgressText(progress),
        detail = detail,
        announce = true,
        modifier = modifier.testTag(LINKED_CHATS_ADDING_TAG),
    ) {
        TextButton(onClick = onDevices, modifier = Modifier.testTag(LINKED_CHATS_ADDING_DEVICES_TAG)) {
            Text(stringResource(R.string.linked_devices))
        }
    }
}

/** Explains older chats left behind and shows the approving device's [closed] count when available. */
@Composable
internal fun MissingOlderChatsBanner(
    onWhy: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    closed: UInt? = null,
) {
    val detail =
        if (closed != null && closed > 0u) {
            val count = closed.toLong()
            pluralStringResource(R.plurals.linked_chats_missing_closed, disappearingPluralQuantity(count), count)
        } else {
            stringResource(R.string.linked_chats_missing_detail)
        }
    DeviceLinkNoticeBanner(
        text = stringResource(R.string.linked_chats_missing_title),
        detail = detail,
        modifier = modifier.testTag(LINKED_CHATS_MISSING_TAG),
    ) {
        TextButton(onClick = onDismiss, modifier = Modifier.testTag(LINKED_CHATS_MISSING_DISMISS_TAG)) {
            Text(stringResource(R.string.dismiss))
        }
        TextButton(onClick = onWhy, modifier = Modifier.testTag(LINKED_CHATS_MISSING_WHY_TAG)) {
            Text(stringResource(R.string.linked_chats_why))
        }
    }
}

/** This device's slot in [account]'s linked devices, read from MDK while [enabled], or null until read. */
@Composable
private fun rememberThisDeviceSlot(
    appState: WhiteNoiseAppState,
    account: String,
    enabled: Boolean,
): String? {
    var slot by remember(account, enabled) { mutableStateOf<String?>(null) }
    LaunchedEffect(account, enabled) {
        if (!enabled) return@LaunchedEffect
        slot =
            runCatchingCancellable { appState.marmotIo { linkedDevices(account) } }
                .getOrNull()
                ?.firstOrNull { it.isThisDevice }
                ?.slotIdHex
    }
    return slot
}

/**
 * MDK's count of [account]'s chats that cannot take a linked device, read while [enabled] and again when [kind]
 * changes: the notice's kind, or a chat opened to linked devices, never every progress step. Null while unread,
 * after a failed read and for another account, so a count that could not be read is never shown as zero or under
 * the wrong profile.
 */
@Composable
private fun rememberClosedChats(
    appState: WhiteNoiseAppState,
    account: String,
    kind: Any?,
    enabled: Boolean,
): Int? {
    var closed by remember(account) { mutableStateOf<Int?>(null) }
    LaunchedEffect(account, kind, enabled) {
        if (!enabled) return@LaunchedEffect
        closed =
            runCatchingCancellable { appState.marmotIo { chatsClosedToLinkedDevices(account).size } }
                .getOrNull()
    }
    return closed
}
