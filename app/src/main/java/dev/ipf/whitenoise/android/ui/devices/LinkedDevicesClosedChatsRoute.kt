@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.devices

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDevicesActivationReason
import dev.ipf.whitenoise.android.state.accountDevicesRefusalDetail
import dev.ipf.whitenoise.android.state.enableGroupAccountDevices
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.chats.rememberSearchChats
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.group.GroupAccountDevicesConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue

/** Refreshes the closed chats when opened and binds navigation and actions to the current account and runtime. */
@Composable
internal fun LinkedDevicesClosedChatsRoute(
    appState: WhiteNoiseAppState,
    devices: LinkedDeviceManagementController,
    onBack: () -> Unit,
    onOpenChat: ((ChatListItem) -> Unit)?,
) {
    val runtime = appState.runtimeGeneration
    val chats = devices.closedChats.orEmpty()
    val ids = remember(chats) { chats.mapTo(hashSetOf()) { it.groupIdHex } }
    val rows = rememberClosedChatRows(appState, devices.accountRef, ids)
    val copy = rememberGroupTitleCopy()
    var pendingGroup by remember(devices, runtime) { mutableStateOf<String?>(null) }
    var activating by remember(devices, runtime) { mutableStateOf(false) }
    LaunchedEffect(devices) { devices.refresh() }
    BackHandler(onBack = onBack)
    LinkedDevicesClosedChatsPage(
        chats = chats,
        title = { id -> rows[id]?.let { chatListItemDisplayTitle(it, appState, copy) } },
        archived = { id -> rows[id]?.group?.archived == true },
        onBack = onBack,
        onOpen = { id ->
            val row = rows[id]
            if (row != null && onOpenChat != null) {
                { if (ownsClosedChats(appState, devices, runtime)) onOpenChat(row) }
            } else {
                null
            }
        },
        onActivate = { id -> if (!activating) pendingGroup = id },
    )
    val group = pendingGroup
    if (group != null) {
        val eligible = chats.any { it.groupIdHex == group && it.canActivate() }
        GroupAccountDevicesConfirmDialog(
            enabled = eligible && !activating,
            onDismiss = { pendingGroup = null },
            onConfirm = {
                pendingGroup = null
                if (eligible && !activating && ownsClosedChats(appState, devices, runtime)) {
                    activating = true
                    appState.launchMutation {
                        try {
                            activateClosedChat(appState, devices, group, runtime)
                        } finally {
                            activating = false
                        }
                    }
                }
            },
        )
    }
}

/** Looks up older and archived chats through the same account-owned lookup that search uses. */
@Composable
private fun rememberClosedChatRows(
    appState: WhiteNoiseAppState,
    account: String,
    ids: Set<String>,
): Map<String, ChatListItem> {
    val controller = appState.chatsController?.takeIf { it.boundAccountRef == account } ?: return emptyMap()
    val chats = rememberSearchChats(controller, ids)
    return remember(chats, ids) { chats.filter { it.group.groupIdHex in ids }.associateBy { it.group.groupIdHex } }
}

/** Only reports errors to the profile that confirmed the change. */
private suspend fun activateClosedChat(
    appState: WhiteNoiseAppState,
    devices: LinkedDeviceManagementController,
    groupId: String,
    runtime: Int,
) {
    runCatchingCancellable {
        appState.enableGroupAccountDevices(devices.accountRef, groupId, runtime)
    }.onFailure {
        if (ownsClosedChats(appState, devices, runtime)) {
            appState.present(R.string.toast_couldnt_enable_account_devices, accountDevicesRefusalDetail(it))
        }
    }
    devices.refresh()
}

/** Rejects navigation and error messages from a Devices page that lost its owner. */
private fun ownsClosedChats(
    appState: WhiteNoiseAppState,
    devices: LinkedDeviceManagementController,
    runtime: Int,
): Boolean = appState.activeAccountRef == devices.accountRef && appState.runtimeGeneration == runtime

/** A lazy list with one section for each reason and controls on eligible chats only. */
@Composable
@Suppress("LongParameterList")
internal fun LinkedDevicesClosedChatsPage(
    chats: List<ChatClosedToLinkedDevicesFfi>,
    title: (String) -> String?,
    archived: (String) -> Boolean,
    onBack: () -> Unit,
    onOpen: (String) -> (() -> Unit)?,
    onActivate: (String) -> Unit,
) {
    val sections = remember(chats) { chats.groupBy(ChatClosedToLinkedDevicesFfi::statusSection) }
    SettingsScaffold(title = stringResource(R.string.linked_chat_sync_title_not_syncing), onBack = onBack) {
        SettingsList {
            if (chats.isEmpty()) {
                item { SettingsCallout(stringResource(R.string.linked_chat_sync_no_closed_chats)) }
            }
            ClosedChatSection.entries.forEach { section ->
                val entries = sections[section] ?: return@forEach
                item(key = section.name) { SettingsSection(title = stringResource(section.title)) }
                groupClosedChatsForDisplay(entries).forEachIndexed { clusterIndex, cluster ->
                    val clusterKey = "${section.name}:$clusterIndex:${cluster.first().groupIdHex}"
                    item(key = clusterKey) {
                        if (cluster.size == 1 && cluster.single().canActivate()) {
                            val chat = cluster.single()
                            ClosedChatStatus(
                                chat,
                                title(chat.groupIdHex) ?: stringResource(R.string.unknown),
                                archived(chat.groupIdHex),
                                onOpen(chat.groupIdHex),
                                onActivate,
                            )
                        } else {
                            SettingsGroup {
                                cluster.forEach { chat ->
                                    val isArchived = archived(chat.groupIdHex)
                                    val open = onOpen(chat.groupIdHex)
                                    row(chat.groupIdHex) { context ->
                                        val chatTitle = title(chat.groupIdHex) ?: stringResource(R.string.unknown)
                                        val detail = stringResource(chat.reasonText())
                                        val subtitle =
                                            if (isArchived) "${stringResource(R.string.archived)}\n$detail" else detail
                                        if (open == null) {
                                            SettingsValue(context, chatTitle, subtitle, leading = null)
                                        } else {
                                            SettingsAction(
                                                context,
                                                chatTitle,
                                                open,
                                                subtitle = subtitle,
                                                leading = null,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Groups consecutive non-activatable chats into a single connected card while keeping each
 * activatable chat paired with its own irreversible admin opt-in button.
 */
internal fun groupClosedChatsForDisplay(entries: List<ChatClosedToLinkedDevicesFfi>) =
    buildList<List<ChatClosedToLinkedDevicesFfi>> {
        var currentPassive = mutableListOf<ChatClosedToLinkedDevicesFfi>()
        for (entry in entries) {
            if (entry.canActivate()) {
                if (currentPassive.isNotEmpty()) {
                    add(currentPassive)
                    currentPassive = mutableListOf()
                }
                add(listOf(entry))
            } else {
                currentPassive += entry
            }
        }
        if (currentPassive.isNotEmpty()) add(currentPassive)
    }

/** The conversation and its irreversible admin action have separate tap targets. */
@Composable
private fun ClosedChatStatus(
    chat: ChatClosedToLinkedDevicesFfi,
    title: String,
    archived: Boolean,
    onOpen: (() -> Unit)?,
    onActivate: (String) -> Unit,
) {
    val detail = stringResource(chat.reasonText())
    val subtitle = if (archived) "${stringResource(R.string.archived)}\n$detail" else detail
    SettingsGroup {
        row("chat") { context ->
            if (onOpen == null) {
                SettingsValue(context, title, subtitle, leading = null)
            } else {
                SettingsAction(context, title, onOpen, subtitle = subtitle, leading = null)
            }
        }
        if (chat.canActivate()) {
            actionRow("activate", R.string.group_account_devices_enable, { onActivate(chat.groupIdHex) })
        }
    }
}

/** Only a chat reported eligible by MarmotKit can offer the opt-in shortcut. */
private fun ChatClosedToLinkedDevicesFfi.canActivate(): Boolean =
    reason == ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF &&
        activation == AccountDevicesActivationFfi.ELIGIBLE

private enum class ClosedChatSection(
    @StringRes val title: Int,
) {
    Automatic(R.string.linked_chat_sync_automatic_title),
    Waiting(R.string.linked_chat_sync_waiting_title),
    Limit(R.string.linked_chat_sync_limit_title),
    Blocked(R.string.linked_chat_sync_blocked_title),
}

/**
 * Uses the reported refusal first. The native runtime schedules activation for eligible chats, including those
 * reported as NOT_ADMIN because the current member cannot also turn it on manually.
 */
private fun ChatClosedToLinkedDevicesFfi.statusSection(): ClosedChatSection =
    when (reason) {
        ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS -> ClosedChatSection.Blocked
        ChatClosedToLinkedDevicesReasonFfi.DEVICE_LIMIT_REACHED -> ClosedChatSection.Limit
        ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF ->
            when (activation) {
                AccountDevicesActivationFfi.ELIGIBLE,
                AccountDevicesActivationFfi.NOT_ADMIN,
                -> ClosedChatSection.Automatic
                AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED -> ClosedChatSection.Limit
                AccountDevicesActivationFfi.LEGACY_GROUP,
                AccountDevicesActivationFfi.ALREADY_ENABLED,
                -> ClosedChatSection.Blocked
                AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT,
                -> ClosedChatSection.Waiting
            }
    }

/** Uses the activation detail only when chat support is off. Relay and slot issues have their own copy. */
@StringRes
internal fun ChatClosedToLinkedDevicesFfi.reasonText(): Int =
    when (reason) {
        ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS -> R.string.group_relays_empty
        ChatClosedToLinkedDevicesReasonFfi.DEVICE_LIMIT_REACHED -> R.string.group_account_devices_limit
        ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF ->
            when (activation) {
                AccountDevicesActivationFfi.ELIGIBLE,
                AccountDevicesActivationFfi.NOT_ADMIN,
                -> R.string.linked_chat_sync_automatic_detail
                else -> accountDevicesActivationReason(activation) ?: R.string.linked_chat_sync_admin_needed
            }
    }
