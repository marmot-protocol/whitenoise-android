@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ClosedChatsBreakdown
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.allowLinkedDevicesIn
import dev.ipf.whitenoise.android.state.readClosedChats
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue

internal const val LINKED_DEVICES_READY_CHATS_TAG = "linked_devices.ready_chats"
internal const val LINKED_DEVICES_ALLOW_READY_TAG = "linked_devices.allow_ready"
internal const val LINKED_DEVICES_WAITING_CHATS_TAG = "linked_devices.waiting_chats"
internal const val LINKED_DEVICES_CANNOT_ADD_TAG = "linked_devices.cannot_add_chats"
internal const val LINKED_DEVICES_CHAT_SYNC_INFO_TAG = "linked_devices.chat_sync_info_row"

/** Which of this device's chats cannot take linked devices yet, and the actions Devices offers for them. */
internal data class LinkedDevicesClosedChats(
    val breakdown: ClosedChatsBreakdown? = null,
    val closedCount: Int? = null,
    val allowing: Boolean = false,
    val onAllowReady: () -> Unit = {},
    val onShowInfo: () -> Unit = {},
)

/**
 * The chats behind the closed-chat count: those this admin can open to linked devices now, by name, with one action
 * for all of them, then how many wait for members to update, for another admin, or are too old. The explanation of
 * how chats come to take linked devices is always offered last.
 */
internal fun LazyListScope.linkedDevicesClosedChats(closed: LinkedDevicesClosedChats) {
    val breakdown = closed.breakdown
    val ready = breakdown?.ready.orEmpty()
    if (ready.isNotEmpty()) {
        item(key = "ready-chats.section") { SettingsSection(stringResource(R.string.closed_chats_ready_section)) }
        item(key = "ready-chats") {
            SettingsGroup(modifier = Modifier.testTag(LINKED_DEVICES_READY_CHATS_TAG)) {
                ready.forEach { chat ->
                    row("ready.${chat.groupIdHex}") { context ->
                        SettingsValue(
                            context = context,
                            title = chat.title ?: stringResource(R.string.unnamed_group),
                            value = stringResource(R.string.closed_chats_ready_value),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                        )
                    }
                }
                row("allow-ready") { context ->
                    SettingsAction(
                        context = context,
                        title = pluralStringResource(R.plurals.closed_chats_allow_ready, ready.size, ready.size),
                        onClick = closed.onAllowReady,
                        enabled = !closed.allowing,
                        modifier = Modifier.testTag(LINKED_DEVICES_ALLOW_READY_TAG),
                        explanation = stringResource(R.string.group_account_devices_confirm_message),
                        leading = { SettingsLeadingIcon(R.drawable.ic_devices) },
                    )
                }
            }
        }
    }
    breakdown?.let { waitingChats(it, closed.closedCount) }
    item(key = "chat-sync-info") {
        SettingsGroup {
            row("chat-sync-info") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.linked_chat_sync_how),
                    onClick = closed.onShowInfo,
                    modifier = Modifier.testTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG),
                    leading = { SettingsLeadingIcon(R.drawable.ic_info) },
                )
            }
        }
    }
}

/**
 * How many closed chats wait on something else, one row per reason MDK gave, archived ready chats left to their own
 * details, then the rest of MDK's [closedCount]: chats that already allow linked devices but cannot add another
 * device now, with why, or, when a chat's answer could not be read, chats whose reason is unknown. Reasons with no
 * chats are left out.
 */
private fun LazyListScope.waitingChats(
    breakdown: ClosedChatsBreakdown,
    closedCount: Int?,
) {
    val reasons =
        listOf(
            R.string.closed_chats_waiting_members to breakdown.waitingForMembers,
            R.string.closed_chats_waiting_admin to breakdown.waitingForAdmin,
            R.string.closed_chats_too_old to breakdown.tooOld,
            R.string.closed_chats_ready_archived to breakdown.readyArchived,
        ).filter { (_, count) -> count > 0 }
    val cannotAdd = closedCount?.let(breakdown::cannotAddDevice) ?: 0
    val unknown = closedCount?.let(breakdown::unknown) ?: 0
    if (reasons.isEmpty() && cannotAdd == 0 && unknown == 0) return
    item(key = "waiting-chats") {
        SettingsGroup(modifier = Modifier.testTag(LINKED_DEVICES_WAITING_CHATS_TAG)) {
            reasons.forEach { (text, count) ->
                row("waiting.$text") { context ->
                    SettingsValue(
                        context = context,
                        title = stringResource(text),
                        value = pluralStringResource(R.plurals.closed_chats_count, count, count),
                        leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                    )
                }
            }
            if (cannotAdd > 0) {
                row("waiting.cannot-add") { context ->
                    SettingsValue(
                        context = context,
                        title = pluralStringResource(R.plurals.closed_chats_cannot_add, cannotAdd, cannotAdd),
                        value = stringResource(R.string.closed_chats_cannot_add_detail),
                        modifier = Modifier.testTag(LINKED_DEVICES_CANNOT_ADD_TAG),
                        leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                    )
                }
            }
            if (unknown > 0) {
                row("waiting.unknown") { context ->
                    SettingsValue(
                        context = context,
                        title = pluralStringResource(R.plurals.closed_chats_unknown, unknown, unknown),
                        value = stringResource(R.string.closed_chats_unknown_detail),
                        leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                    )
                }
            }
        }
    }
}

/** Confirms allowing linked devices in [count] chats at once, which no member can undo in any of them. */
@Composable
internal fun AllowReadyChatsDialog(
    count: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = pluralStringResource(R.plurals.closed_chats_allow_ready_confirm_title, count, count),
        message = stringResource(R.string.group_account_devices_confirm_message),
        confirmLabel = stringResource(R.string.group_account_devices_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/**
 * Loads the closed-chat breakdown for [account] while [management] counts any closed chats, reading it again after
 * the user allows linked devices, and shows the confirmation and the explanation sheet the section opens. Allowing
 * also re-reads the count, which MDK announces no event for.
 */
@Composable
internal fun rememberLinkedDevicesClosedChats(
    appState: WhiteNoiseAppState,
    account: String,
    management: DeviceManagement,
): LinkedDevicesClosedChats {
    val closedCount = management.devices.counts.closedToLinkedDevices
    var reads by remember(account) { mutableIntStateOf(0) }
    var allowing by remember(account) { mutableStateOf(false) }
    var confirmOpen by rememberSaveable(account) { mutableStateOf(false) }
    var infoOpen by rememberSaveable(account) { mutableStateOf(false) }
    // Keyed to the account, so another profile's chats are never shown, or allowed, under this one.
    var breakdown by remember(account) { mutableStateOf<ClosedChatsBreakdown?>(null) }
    LaunchedEffect(account, closedCount, reads) {
        // A count that could not be read keeps the last breakdown rather than calling every chat open.
        if (closedCount == null) return@LaunchedEffect
        breakdown = if (closedCount > 0) appState.readClosedChats(account) ?: breakdown else ClosedChatsBreakdown()
    }
    val ready = breakdown?.ready.orEmpty()
    // A confirmation left open when the last ready chat went never reopens by itself.
    LaunchedEffect(ready.isEmpty()) { if (ready.isEmpty()) confirmOpen = false }
    if (confirmOpen && ready.isNotEmpty()) {
        AllowReadyChatsDialog(
            count = ready.size,
            onConfirm = {
                confirmOpen = false
                allowing = true
                // On the app's scope, as in Chat details, so leaving Devices does not stop a confirmed run midway.
                appState.launchMutation {
                    try {
                        val allowed = appState.allowLinkedDevicesIn(account, ready.map { it.groupIdHex })
                        if (allowed > 0) management.refresh()
                    } finally {
                        allowing = false
                        reads++
                    }
                }
            },
            onDismiss = { confirmOpen = false },
        )
    }
    if (infoOpen) LinkedDevicesChatSyncInfoSheet(closedCount ?: 0, onDismiss = { infoOpen = false })
    return LinkedDevicesClosedChats(
        breakdown = breakdown,
        closedCount = closedCount,
        allowing = allowing,
        onAllowReady = { confirmOpen = true },
        onShowInfo = { infoOpen = true },
    )
}
