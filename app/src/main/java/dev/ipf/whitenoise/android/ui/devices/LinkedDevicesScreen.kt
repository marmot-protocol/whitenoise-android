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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.state.LinkedDeviceRow
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue
import java.time.format.FormatStyle

internal const val LINKED_DEVICES_LIST_TAG = "linked_devices.list"
internal const val LINKED_DEVICES_ERROR_TAG = "linked_devices.error"
internal const val LINKED_DEVICES_RETRY_TAG = "linked_devices.retry"
internal const val LINKED_DEVICES_EMPTY_TAG = "linked_devices.empty"
internal const val LINKED_DEVICES_LOADING_TAG = "linked_devices.loading"
internal const val LINKED_DEVICES_LINK_THIS_TAG = "linked_devices.link_this_device"
internal const val LINKED_DEVICES_MOVE_FINISH_LINKING_TAG = "linked_devices.move.finish_linking"
internal const val LINKED_DEVICES_CHAT_SYNC_INFO_TAG = "linked_devices.chat_sync_info_row"
internal const val LINKED_DEVICES_STATUS_GROUP_TAG = "linked_devices.status_group"

/**
 * The Linked devices hub for [state]. Urgent security and sync alerts sit as compact tappable strips at the top,
 * followed by clean 2-line device rows under Your devices, a compact status group (chats not on linked devices
 * and sign-ins to review), linking guidance, recent link requests, and the Advanced section.
 */
@Suppress("LongParameterList")
@Composable
internal fun LinkedDevicesContent(
    state: LinkedDeviceRosterState,
    onBack: () -> Unit,
    linking: LinkedDevicesLinking = LinkedDevicesLinking(),
    actions: LinkedDevicesActions = LinkedDevicesActions(),
    health: LinkedDevicesHealth = LinkedDevicesHealth(),
    showLoading: Boolean = true,
    onShowChatSyncInfo: (() -> Unit)? = null,
    onOpenSignInReview: (() -> Unit)? = null,
) {
    var showCompromiseDialog by rememberSaveable { mutableStateOf(false) }
    var showLeftoverDialog by rememberSaveable { mutableStateOf(false) }
    var inlineSignInReview by rememberSaveable { mutableStateOf(false) }

    if (inlineSignInReview && onOpenSignInReview == null) {
        SignInReviewPage(
            state = health.review,
            actions = actions.review,
            onBack = { inlineSignInReview = false },
        )
        return
    }
    SettingsScaffold(title = stringResource(R.string.linked_devices_title), onBack = onBack) {
        SettingsList(modifier = Modifier.testTag(LINKED_DEVICES_LIST_TAG)) {
            linkedDevicesAlertStrips(
                health = health,
                onOpenCompromise = { showCompromiseDialog = true },
                onRepair = actions.onRepair,
                onOpenLeftoverChats = { showLeftoverDialog = true },
            )
            if (state.readFailed) linkedDevicesFailure(state.refreshing, actions.onRetry)
            linkedDevicesRoster(state, showLoading, actions.onOpenDevice)
            linkedDevicesStatusGroup(
                health = health,
                onShowChatSyncInfo = onShowChatSyncInfo,
                onOpenSignInReview = onOpenSignInReview ?: { inlineSignInReview = true },
            )
            linkedDevicesMoves(linking, actions.onDismissMoveSibling)
            linkedDevicesLinking(state, linking, actions.onLinkThisDevice)
            linkedDevicesActivity(health.linkActivity)
            linkedDevicesAdvanced(state, linking, health, actions.onLinkThisDevice, actions.onRepair)
        }
    }
    LinkedDevicesHubOverlays(
        health = health,
        actions = actions.review,
        showCompromiseDialog = showCompromiseDialog,
        showLeftoverDialog = showLeftoverDialog,
        onDismissCompromise = { showCompromiseDialog = false },
        onDismissLeftover = { showLeftoverDialog = false },
    )
}

@Composable
private fun LinkedDevicesHubOverlays(
    health: LinkedDevicesHealth,
    actions: SignInReviewActions,
    showCompromiseDialog: Boolean,
    showLeftoverDialog: Boolean,
    onDismissCompromise: () -> Unit,
    onDismissLeftover: () -> Unit,
) {
    if (showCompromiseDialog && health.review.warning.isNotEmpty()) {
        ProtectYourAccountDialog(
            warning = health.review.warning,
            busy = health.review.busy,
            onHideWarning = {
                onDismissCompromise()
                actions.onDismissWarning()
            },
            onDismiss = onDismissCompromise,
        )
    }
    val leftoverCount = health.counts.holdingRemovedDevice?.takeIf { it > 0 }
    if (showLeftoverDialog && leftoverCount != null) {
        RemovedDeviceChatsDialog(count = leftoverCount, onDismiss = onDismissLeftover)
    }
}

/** The failure notice and its retry, placed above the rows that were already read. */
private fun LazyListScope.linkedDevicesFailure(
    refreshing: Boolean,
    onRetry: () -> Unit,
) {
    item(key = "error") {
        SettingsCallout(
            text = stringResource(R.string.linked_devices_load_failed),
            isError = true,
            modifier = Modifier.testTag(LINKED_DEVICES_ERROR_TAG).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    item(key = "retry") {
        SettingsGroup {
            actionRow(
                "retry",
                R.string.retry,
                onRetry,
                iconRes = R.drawable.ic_refresh,
                modifier = Modifier.testTag(LINKED_DEVICES_RETRY_TAG),
                enabled = !refreshing,
            )
        }
    }
}

/** The loading note before the first read, the empty note, or clean 2-line device rows under Your devices. */
private fun LazyListScope.linkedDevicesRoster(
    state: LinkedDeviceRosterState,
    showLoading: Boolean,
    onOpenDevice: (String) -> Unit,
) {
    val roster = state.roster
    when {
        roster == null && !state.readFailed && !showLoading -> Unit
        roster == null && !state.readFailed ->
            item(key = "loading") {
                SettingsCallout(
                    stringResource(R.string.linked_devices_loading),
                    Modifier.testTag(LINKED_DEVICES_LOADING_TAG),
                )
            }
        roster == null -> Unit
        roster.isEmpty ->
            item(key = "empty") {
                SettingsCallout(
                    stringResource(R.string.linked_devices_empty),
                    Modifier.testTag(LINKED_DEVICES_EMPTY_TAG),
                )
            }
        else -> {
            val allDevices = listOfNotNull(roster.thisDevice) + roster.others + roster.removing
            item(key = "section.devices") { SettingsSection(stringResource(R.string.linked_devices_your_devices)) }
            item(key = "group.devices") {
                SettingsGroup(modifier = Modifier.testTag("linked_devices.group.devices")) {
                    allDevices.forEach { device ->
                        row(device.slotIdHex) { context ->
                            SettingsLink(
                                context = context,
                                title = device.label.ifBlank { stringResource(R.string.linked_devices_unnamed) },
                                onClick = { onOpenDevice(device.slotIdHex) },
                                subtitle = linkedDeviceRowSubtitle(device),
                                modifier = Modifier.testTag("linked_devices.device.${device.slotIdHex}"),
                                explanation = stringResource(R.string.explanation_linked_device_row),
                                leading = { SettingsLeadingIcon(linkedDeviceIcon(device.platform)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Compact status group: Chats not on linked devices (when > 0) and Sign-ins to review (always accurate). */
private fun LazyListScope.linkedDevicesStatusGroup(
    health: LinkedDevicesHealth,
    onShowChatSyncInfo: (() -> Unit)?,
    onOpenSignInReview: () -> Unit,
) {
    val closed = health.counts.closedToLinkedDevices?.takeIf { it > 0 }
    item(key = "status-group") {
        SettingsGroup(modifier = Modifier.testTag(LINKED_DEVICES_STATUS_GROUP_TAG)) {
            if (closed != null) {
                row("chats-not-on-linked") { context ->
                    val title = stringResource(R.string.devices_chats_not_on_linked)
                    val subtitle = pluralStringResource(R.plurals.devices_count_to_check, closed, closed)
                    if (onShowChatSyncInfo != null) {
                        SettingsLink(
                            context = context,
                            title = title,
                            subtitle = subtitle,
                            onClick = onShowChatSyncInfo,
                            modifier = Modifier.testTag(LINKED_DEVICES_CHAT_SYNC_INFO_TAG),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                        )
                    } else {
                        SettingsValue(
                            context = context,
                            title = title,
                            value = subtitle,
                            modifier = Modifier.testTag(LINKED_DEVICES_CLOSED_CHATS_TAG),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_chat_bubble_outline) },
                        )
                    }
                }
            }
            row("sign-ins-review") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.sign_ins_section),
                    subtitle = signInReviewStatusSummary(health.review.list, health.review.mine),
                    onClick = onOpenSignInReview,
                    modifier = Modifier.testTag(SIGN_INS_REVIEW_ROW_TAG),
                    leading = { SettingsLeadingIcon(R.drawable.ic_devices) },
                )
            }
        }
    }
}

/**
 * Compact 2-line subtitle for a hub device row:
 * - This device: "This device · <platform>" (plus progress/state when present)
 * - Other devices: prioritizes status (Joining/Adding chats, Removal in progress, Inactive) > Last active > platform.
 */
@Composable
internal fun linkedDeviceRowSubtitle(device: LinkedDeviceRow): String =
    when {
        device.isThisDevice ->
            buildList {
                add(stringResource(R.string.linked_devices_this_device))
                device.platform.takeIf(String::isNotBlank)?.let(::add)
                device.chatProgress?.let { add(linkChatProgressText(it)) }
                linkedDeviceStateLabel(device)?.let { add(stringResource(it)) }
            }.joinToString(" · ")
        device.chatProgress != null -> linkChatProgressText(device.chatProgress)
        linkedDeviceStateLabel(device) != null -> stringResource(requireNotNull(linkedDeviceStateLabel(device)))
        else ->
            device.lastActiveAtSeconds
                ?.let { deviceDate(it, withTime = false) }
                ?.let { stringResource(R.string.linked_devices_active_on, it) }
                ?: device.platform.ifBlank { device.client }
    }

/**
 * The facts for a device's detail page: client, platform, link date, linker, last active time (when observed),
 * any chat join progress, and any non-active state MDK reports.
 */
@Composable
internal fun linkedDeviceSummary(
    device: LinkedDeviceRow,
    linkHistory: Boolean = true,
): List<String> =
    buildList {
        device.client.takeIf(String::isNotBlank)?.let(::add)
        device.platform.takeIf(String::isNotBlank)?.let(::add)
        if (linkHistory) {
            deviceDate(device.linkedAtSeconds, withTime = false)?.let {
                add(stringResource(R.string.linked_devices_linked_on, it))
            }
            device.linkedByLabel?.let { linker ->
                val name = linker.ifBlank { stringResource(R.string.linked_devices_unnamed) }
                add(stringResource(R.string.linked_devices_linked_by, name))
            }
        }
        if (!device.isThisDevice) {
            device.lastActiveAtSeconds
                ?.let { deviceDate(it, withTime = true) }
                ?.let { add(stringResource(R.string.linked_devices_active_on, it)) }
        }
        device.chatProgress?.let { add(linkChatProgressText(it)) }
        linkedDeviceStateLabel(device)?.let { add(stringResource(it)) }
    }

/**
 * The state line for [device], or null for an active device. A pending removal outranks the roster's status, and
 * the roster's status outranks this device's own judgement that a sibling has been quiet for 30 days.
 */
internal fun linkedDeviceStateLabel(device: LinkedDeviceRow): Int? =
    when {
        device.removalPending -> R.string.linked_devices_removal_pending
        device.status == LinkedDeviceStatusFfi.INACTIVE -> R.string.linked_devices_status_inactive
        device.status == LinkedDeviceStatusFfi.LEAVING -> R.string.linked_devices_status_leaving
        device.status == LinkedDeviceStatusFfi.MOVED -> R.string.linked_devices_status_moved
        device.inactive -> R.string.linked_devices_judged_inactive
        else -> null
    }

/** [epochSeconds] as a local medium date, with a short time when asked; null when MDK gave no usable stamp. */
internal fun deviceDate(
    epochSeconds: Long,
    withTime: Boolean,
): String? =
    IdentityFormatter
        .dateTime(
            epochSeconds.coerceAtLeast(0).toULong(),
            dateStyle = FormatStyle.MEDIUM,
            timeStyle = FormatStyle.SHORT.takeIf { withTime },
        ).takeIf(String::isNotEmpty)

/** MDK counts outstanding Adds on an approving device and outstanding joins on the receiving device. */
@Composable
internal fun linkChatProgressText(progress: LinkChatProgressFfi): String {
    val text = if (progress.onNewDevice) R.string.link_device_joining_chats else R.string.link_device_adding_chats
    val done = progress.total - progress.remaining.coerceAtMost(progress.total)
    return stringResource(text, done.toLong(), progress.total.toLong())
}

/** Offers the status page only when MarmotKit reported at least one closed chat. */
internal fun chatSyncInfoEntry(
    closed: Int?,
    open: () -> Unit,
): (() -> Unit)? = open.takeIf { (closed ?: 0) > 0 }
