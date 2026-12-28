@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.DeviceGroupMoveStateFfi
import dev.ipf.marmotkit.DeviceGroupMoveViewFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkActivityView
import dev.ipf.whitenoise.android.state.DeviceLinkAttempt
import dev.ipf.whitenoise.android.state.LinkedDeviceChatCounts
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue

/**
 * What the roster screen needs beyond the rows: whether linking is offered, how far this device's link is, the
 * moves MDK reports for it, whether a device this one approved is still joining and whether a command is running.
 */
internal data class LinkedDevicesLinking(
    val newDevice: NewDeviceLinkStateFfi? = null,
    val moves: List<DeviceGroupMoveViewFfi> = emptyList(),
    val approvedLinkJoining: Boolean = false,
    val busy: Boolean = false,
)

/** What the roster screen can ask its owner to do. */
internal data class LinkedDevicesActions(
    val onRetry: () -> Unit = {},
    val onLinkThisDevice: () -> Unit = {},
    val onDismissMoveSibling: (moveId: String, slotIdHex: String) -> Unit = { _, _ -> },
    val onOpenDevice: (slotIdHex: String) -> Unit = {},
    val onRepair: () -> Unit = {},
    val review: SignInReviewActions = SignInReviewActions(),
)

/**
 * What MDK reports about this device's standing beside the roster: the chat counts, whether its KeyPackage refresh
 * is overdue, whether it can no longer keep up with its device group, recent incoming link requests,
 * and the sign-ins and warning under review.
 */
internal data class LinkedDevicesHealth(
    val counts: LinkedDeviceChatCounts = LinkedDeviceChatCounts(),
    val keyPackageRefreshOverdue: Boolean = false,
    val stalled: Boolean = false,
    val repairNeedsConfirmation: Boolean = false,
    val busy: Boolean = false,
    val review: SignInReviewState = SignInReviewState(),
    val missedLinks: List<DeviceLinkAttempt> = emptyList(),
    val linkActivity: DeviceLinkActivityView? = null,
)

/** Whether a move is still under way. MDK accepts no further move or link request while one is. */
internal fun DeviceGroupMoveViewFfi.pending(): Boolean {
    val waiting = state == DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME
    return waiting || state == DeviceGroupMoveStateFfi.JOINING
}

/**
 * The line for a move's [state]. Waiting and joining are never worded as moved: only MDK's Made says so, and a
 * failed move says the earlier trust still stands.
 */
internal fun deviceMoveStateLabel(state: DeviceGroupMoveStateFfi): Int =
    when (state) {
        DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME -> R.string.device_move_waiting
        DeviceGroupMoveStateFfi.JOINING -> R.string.device_move_joining
        DeviceGroupMoveStateFfi.MADE -> R.string.device_move_made
        DeviceGroupMoveStateFfi.FAILED -> R.string.device_move_failed
    }

/** Whether this device's own link is still under way, so the roster offers to return to it. */
internal fun NewDeviceLinkStateFfi?.inProgress(): Boolean {
    val settled = this is NewDeviceLinkStateFfi.Linked || this is NewDeviceLinkStateFfi.Ended
    return this != null && !settled
}

/**
 * This device's moves between sets of the account's devices, as MDK reports them. Each shows its state, a note when
 * devices rejected earlier were already linked in the destination, and one reminder per recognized device left
 * behind. Dismissing a reminder only hides it; the reminders are guidance and never decide whom to trust.
 */
internal fun LazyListScope.linkedDevicesMoves(
    linking: LinkedDevicesLinking,
    onDismissSibling: (moveId: String, slotIdHex: String) -> Unit,
) {
    if (linking.moves.isEmpty()) return
    item(key = "section.moves") { SettingsSection(stringResource(R.string.device_move_section)) }
    linking.moves.forEach { move ->
        item(key = "move.${move.moveId}") {
            SettingsCallout(
                text = stringResource(deviceMoveStateLabel(move.state)),
                isError = move.state == DeviceGroupMoveStateFfi.FAILED,
                modifier = Modifier.testTag("linked_devices.move.${move.moveId}"),
            )
        }
        if (move.overriddenRejectionSlots.isNotEmpty()) {
            item(key = "move.${move.moveId}.overridden") {
                SettingsExplainer(stringResource(R.string.device_move_overridden))
            }
        }
        val reminders = move.oldSiblings.filter { it.questionSuppressed }
        if (reminders.isNotEmpty()) {
            item(key = "move.${move.moveId}.siblings") {
                SettingsGroup {
                    reminders.forEach { sibling ->
                        row(sibling.slotIdHex) { context ->
                            SettingsAction(
                                context = context,
                                title = stringResource(R.string.device_move_dismiss),
                                subtitle = deviceMoveSiblingReminder(sibling.label),
                                onClick = { onDismissSibling(move.moveId, sibling.slotIdHex) },
                                enabled = !linking.busy,
                                modifier = Modifier.testTag("linked_devices.move.dismiss.${sibling.slotIdHex}"),
                                explanation = stringResource(R.string.device_move_dismiss_detail),
                                leading = { SettingsLeadingIcon(R.drawable.ic_device) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The reminder that a recognized device stayed in the earlier set, named when MDK knows its label. */
@Composable
private fun deviceMoveSiblingReminder(label: String): String =
    if (label.isBlank()) {
        stringResource(R.string.device_move_old_sibling_unnamed)
    } else {
        stringResource(R.string.device_move_old_sibling, label)
    }

/** Sign-in review must point here only while Devices offers the local linking row. */
internal fun LinkedDeviceRosterState.showsLinkThisDevice(newDevice: NewDeviceLinkStateFfi?): Boolean =
    newDevice.inProgress() || roster?.hasOtherDevices == false

/**
 * The linking section. Link this device shows once the roster is read and lists no sibling, or while this device's
 * link is under way, followed by a clear platform-neutral card explaining how to add another device.
 */
internal fun LazyListScope.linkedDevicesLinking(
    state: LinkedDeviceRosterState,
    linking: LinkedDevicesLinking,
    onLinkThisDevice: () -> Unit,
) {
    if (state.showsLinkThisDevice(linking.newDevice)) {
        val detail =
            when {
                linking.newDevice == NewDeviceLinkStateFfi.WaitingForAnswer -> R.string.link_device_waiting_other_title
                linking.newDevice is NewDeviceLinkStateFfi.Comparing -> R.string.link_device_compare_title
                linking.newDevice.inProgress() -> R.string.link_device_in_progress
                else -> R.string.link_device_this_detail
            }
        item(key = "link-this-device") {
            LinkThisDeviceRow(R.string.link_device_this_title, detail, !linking.busy, onLinkThisDevice)
        }
    }
    item(key = "add-device") {
        SettingsGroup {
            row("add_new_device") { context ->
                SettingsValue(
                    context = context,
                    title = stringResource(R.string.link_device_add_title),
                    value = stringResource(R.string.link_device_add_steps),
                    leading = { SettingsLeadingIcon(R.drawable.ic_devices) },
                )
            }
        }
    }
}

/**
 * Advanced actions grouped at the bottom of the screen: Move this device (once linked and idle) and Link this device
 * again (when not already shown in the top stalled alert strip).
 */
internal fun LazyListScope.linkedDevicesAdvanced(
    state: LinkedDeviceRosterState,
    linking: LinkedDevicesLinking,
    health: LinkedDevicesHealth,
    onMoveThisDevice: () -> Unit,
    onRepair: () -> Unit,
) {
    val showMove =
        !linking.newDevice.inProgress() &&
            state.roster?.hasOtherDevices == true &&
            linking.moves.none { it.pending() }
    val showRepair = !health.needsRepairNotice && (state.roster != null || state.readFailed)
    if (!showMove && !showRepair) return
    item(key = "section.advanced") { SettingsSection(stringResource(R.string.device_move_advanced)) }
    item(key = "group.advanced") {
        SettingsGroup {
            if (showMove) {
                row("move_this_device") { context ->
                    SettingsLink(
                        context = context,
                        title = stringResource(R.string.device_move_title),
                        onClick = onMoveThisDevice,
                        modifier = Modifier.testTag(LINKED_DEVICES_LINK_THIS_TAG),
                        explanation = stringResource(R.string.device_move_detail),
                        subtitle = stringResource(R.string.device_move_detail),
                        enabled = !linking.busy,
                        leading = { SettingsLeadingIcon(R.drawable.ic_link) },
                    )
                }
            }
            if (showRepair) {
                actionRow(
                    "repair",
                    R.string.devices_repair,
                    onRepair,
                    iconRes = R.drawable.ic_refresh,
                    explanationRes = R.string.devices_repair_confirm,
                    subtitleRes = R.string.devices_repair_detail,
                    modifier = Modifier.testTag(LINKED_DEVICES_REPAIR_TAG),
                    enabled = !health.busy,
                    destructive = true,
                )
            }
        }
    }
    if (showMove && linking.approvedLinkJoining) {
        item(key = "move-finish-linking") {
            SettingsCallout(
                stringResource(R.string.device_move_finish_linking),
                Modifier.testTag(LINKED_DEVICES_MOVE_FINISH_LINKING_TAG),
            )
        }
    }
}

/** The row that starts this device's link or move, saying under its [title] what it does or how far it is. */
@Composable
private fun LinkThisDeviceRow(
    title: Int,
    detail: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    SettingsGroup {
        row("link_this_device") { context ->
            SettingsLink(
                context = context,
                title = stringResource(title),
                onClick = onClick,
                modifier = Modifier.testTag(LINKED_DEVICES_LINK_THIS_TAG),
                explanation = stringResource(detail),
                subtitle = stringResource(detail),
                enabled = enabled,
                leading = { SettingsLeadingIcon(R.drawable.ic_link) },
            )
        }
    }
}
