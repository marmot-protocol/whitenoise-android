@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.DisbandRequestFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.disbandGroup
import dev.ipf.whitenoise.android.state.enableAccountDevices
import dev.ipf.whitenoise.android.state.enableGroupDisbanding
import dev.ipf.whitenoise.android.state.offersLocalAbandonment
import dev.ipf.whitenoise.android.state.pendingGroupEdit
import dev.ipf.whitenoise.android.state.presentedRetentionSeconds
import dev.ipf.whitenoise.android.state.updateMessageRetention
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsValue
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val GROUP_MANAGEMENT_SCREEN_TAG = "group_management.screen"

/** Group-wide policy, relays, linked-device readiness, and admin governance controls (mirrors Settings → Account). */
@Composable
internal fun GroupManagementScreen(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    onOpenRelays: () -> Unit,
    onOpenMediaServers: () -> Unit,
    onBack: () -> Unit,
    feedback: @Composable () -> Unit = {},
) {
    val controller = inputs.sheets.controller
    val appState = inputs.sheets.appState
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val selfMember =
        controller.members.firstOrNull { GroupProjector.isActiveAccountMember(it, activeAccountIdHex) }
    val showAdminSection = inputs.canEdit
    val management = controller.managementState
    val showDisbandDanger =
        controller.isSelfMember &&
            !inputs.groupTerminal &&
            management != null &&
            management.disbandRequest !is DisbandRequestFfi.Pending &&
            management.disbandingEnabled &&
            management.canDisband
    val showResetDanger = controller.group.offersLocalAbandonment()
    val pendingInvites = rememberManagementPendingInvites(inputs)
    val titleRes = if (showAdminSection) R.string.group_management_title else R.string.group_policy_section
    SettingsScaffold(
        title = stringResource(titleRes),
        onBack = onBack,
        modifier = Modifier.testTag(GROUP_MANAGEMENT_SCREEN_TAG),
    ) {
        GroupManagementList(pendingInvites) {
            item(key = "feedback") { feedback() }
            item(key = "policy_group") { GroupPolicySectionGroup(inputs, onOpenRelays, onOpenMediaServers) }
            if (!showAdminSection) {
                item(key = "policy_admin_only") {
                    SettingsExplainer(text = stringResource(R.string.group_policy_admin_only_hint))
                }
            }
            if (showAdminSection) {
                item(key = "admin_group") { GroupAdministrationSectionGroup(inputs, actions, selfMember) }
            }
            groupManagementPendingInvites(inputs, pendingInvites)
            if (showResetDanger || showDisbandDanger) {
                item(key = "management_danger") {
                    GroupManagementDangerGroup(
                        inputs = inputs,
                        actions = actions,
                        showReset = showResetDanger,
                        showDisband = showDisbandDanger,
                    )
                }
            }
            if (controller.isSelfMember) {
                item(key = "disband_status") { GroupDisbandOverviewStatus(controller, appState, actions) }
            }
        }
    }
    GroupManagementDialogs(inputs, actions)
}

/** Group-wide policy controls: edit info, disappearing messages, relays, media servers, and linked devices. */
@Composable
private fun GroupPolicySectionGroup(
    inputs: GroupDetailsOverviewInputs,
    onOpenRelays: () -> Unit,
    onOpenMediaServers: () -> Unit,
) {
    val controller = inputs.sheets.controller
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    var showEditGroup by inputs.sheets.showEditGroupState
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    var accountDevicesConfirmOpen by inputs.accountDevicesConfirmOpenState
    val relayCount = groupRelayDisplayList(controller.group.relays).size
    SettingsGroup(
        modifier = Modifier.testTag("group_management.policy"),
        destination = "group-management",
        surface = "group-policy",
    ) {
        if (inputs.canShowEditAction) {
            row("edit_group") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.edit_group_info_title),
                    routeKey = "edit",
                    onClick = { showEditGroup = true },
                    enabled = activeMutation == null && !controller.mutationInFlight,
                    leading = { SettingsLeadingIcon(R.drawable.ic_edit) },
                )
            }
        }
        groupDisappearingPolicyRow(
            disappearingSecs = controller.presentedRetentionSeconds,
            saving = controller.pendingGroupEdit?.retentionSeconds != null,
            canEdit = inputs.canEdit,
            mutationsBlocked = mutationsBlocked,
            onOpenPicker = { showDisappearingPicker = true },
        )
        row("relays") { rowContext ->
            SettingsLink(
                context = rowContext,
                title = stringResource(groupRelaysTitleRes(isDm = false)),
                value = pluralStringResource(R.plurals.chat_relay_count, relayCount, relayCount),
                explanation = stringResource(R.string.explanation_chat_info_relays),
                routeKey = "relays",
                onClick = onOpenRelays,
                modifier = Modifier.testTag("chat_info.relays"),
                leading = { SettingsLeadingIcon(R.drawable.ic_settings_cell_tower) },
            )
        }
        groupMediaServersRow(controller, onOpenMediaServers)
        groupPolicyAccountDevicesRows(controller, inputs.accountDevicesReadiness, mutationsBlocked) {
            accountDevicesConfirmOpen = true
        }
    }
}

/**
 * The linked-devices rows for a member. Only an answer read during this visit opens the confirmation. When that read
 * failed, tapping the row reads again instead, and the action turns on nothing until the new answer arrives.
 */
private fun SettingsGroupScope.groupPolicyAccountDevicesRows(
    controller: ConversationController,
    readiness: AccountDevicesReadinessFfi?,
    mutationsBlocked: Boolean,
    onEnableRequested: () -> Unit,
) {
    if (!controller.isSelfMember) return
    val devices = controller.accountDevices
    val confirmed = devices.confirmedForVisit
    val readFailed = devices.freshReadFailed
    if (readiness == null && readFailed) {
        actionRow(
            "retry_account_devices_readiness",
            R.string.retry,
            { devices.revision?.let(devices::request) },
            iconRes = R.drawable.ic_device,
            subtitleRes = R.string.group_account_devices_title,
            modifier = Modifier.testTag(GROUP_ACCOUNT_DEVICES_RETRY_TAG),
            enabled = !mutationsBlocked,
        )
        return
    }
    val enabled = !mutationsBlocked && (confirmed || readFailed)
    groupAccountDevicesRows(readiness, controller.waitingNames(), enabled) {
        if (confirmed) onEnableRequested() else devices.revision?.let(devices::request)
    }
}

/**
 * The chat's timer row: editable for admins, read-only for members, with the offline notice while a timer is on. A
 * timer MDK has not confirmed yet says that it is being saved.
 */
internal fun SettingsGroupScope.groupDisappearingPolicyRow(
    disappearingSecs: ULong,
    saving: Boolean,
    canEdit: Boolean,
    mutationsBlocked: Boolean,
    onOpenPicker: () -> Unit,
) {
    row("disappearing") { rowContext ->
        val timerValue = disappearingMessagesLabel(disappearingSecs)
        // An active timer keeps its offline risk readable without opening the picker, for members who cannot edit it.
        val supporting =
            when {
                saving -> stringResource(R.string.photo_editor_saving_action)
                disappearingSecs > 0UL -> stringResource(R.string.disappearing_offline_notice)
                else -> null
            }
        if (canEdit) {
            SettingsLink(
                context = rowContext,
                title = stringResource(R.string.disappearing_messages),
                value = timerValue,
                subtitle = supporting,
                explanation = stringResource(R.string.explanation_chat_info_disappearing),
                onClick = onOpenPicker,
                enabled = disappearingTimerEditable(canEdit, mutationsBlocked),
                leading = { SettingsLeadingIcon(R.drawable.ic_timer) },
            )
        } else {
            SettingsValue(
                context = rowContext,
                title = stringResource(R.string.disappearing_messages),
                value = timerValue,
                supporting = supporting,
                explanation = stringResource(R.string.explanation_chat_info_disappearing),
                leading = { SettingsLeadingIcon(R.drawable.ic_timer) },
            )
        }
    }
}

@Composable
private fun GroupAdministrationSectionGroup(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    selfMember: AppGroupMemberRecordFfi?,
) {
    val controller = inputs.sheets.controller
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    var showTransferAdmin by inputs.sheets.review.showTransferAdminState
    var transferThenLeaveName by inputs.sheets.review.transferThenLeaveNameState
    var pendingConfirm by inputs.sheets.review.pendingReview
    SettingsGroup(
        modifier = Modifier.testTag("chat_info.lifecycle"),
        destination = "group-management",
        surface = "group-administration",
    ) {
        transferAdminRow(
            enabled = !mutationsBlocked && controller.transferAdminCandidates().isNotEmpty(),
            onClick = {
                transferThenLeaveName = null
                showTransferAdmin = true
            },
        )
        if (selfMember != null) {
            stepDownRow(
                enabled = !mutationsBlocked,
                inProgress = activeMutation?.action == GroupMutationAction.SelfDemoteAdmin,
                onClick = {
                    pendingConfirm =
                        if (controller.isSoleAdminWithOtherMembers) {
                            DetailsConfirm.StepDownSoleAdmin
                        } else {
                            DetailsConfirm.StepDownAdmin(selfMember)
                        }
                },
            )
        }
        if (controller.isSelfMember) {
            groupDisbandEnableRow(
                management = controller.managementState,
                enabled = !mutationsBlocked,
                enableInProgress = activeMutation?.action == GroupMutationAction.EnableDisbanding,
                onEnable = {
                    actions.runMutation(
                        action = GroupMutationAction.EnableDisbanding,
                        mutation = { controller.enableGroupDisbanding() },
                    )
                },
            )
        }
    }
}

@Composable
private fun GroupManagementDangerGroup(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    showReset: Boolean,
    showDisband: Boolean,
) {
    val controller = inputs.sheets.controller
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    var disbandConfirmOpen by inputs.disbandConfirmOpenState
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Related).testTag("group_management.danger"),
        destination = "group-management",
        surface = "group-disband-danger",
    ) {
        if (showReset) {
            resetDangerRow(
                isDm = false,
                enabled = !mutationsBlocked,
                inProgress = activeMutation?.action == GroupMutationAction.Reset,
                onClick = actions::reviewAbandonment,
            )
        }
        if (showDisband) {
            groupDisbandDangerRow(
                management = controller.managementState,
                enabled = !mutationsBlocked,
                disbandInProgress = activeMutation?.action == GroupMutationAction.Disband,
                onDisbandRequested = { disbandConfirmOpen = true },
            )
        }
    }
}

private fun SettingsGroupScope.transferAdminRow(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    row("transfer_admin") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.transfer_admin),
            explanation = stringResource(R.string.explanation_chat_info_transfer_admin),
            onClick = onClick,
            modifier = Modifier.testTag("chat_info.transfer_admin"),
            enabled = enabled,
            leading = { SettingsLeadingIcon(R.drawable.ic_swap_vert) },
        )
    }
}

private fun SettingsGroupScope.stepDownRow(
    enabled: Boolean,
    inProgress: Boolean,
    onClick: () -> Unit,
) {
    row("step_down") { rowContext ->
        SettingsAction(
            context = rowContext,
            title = stringResource(R.string.step_down_as_admin),
            explanation = stringResource(R.string.explanation_chat_info_step_down),
            onClick = onClick,
            enabled = enabled,
            leading = { DangerLeading(icon = R.drawable.ic_admin_panel_settings, inProgress = inProgress) },
        )
    }
}

@Composable
private fun GroupManagementDialogs(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val actingMemberHex = inputs.sheets.review.actingMemberHex
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    var disbandConfirmOpen by inputs.disbandConfirmOpenState
    var accountDevicesConfirmOpen by inputs.accountDevicesConfirmOpenState
    DisappearingTimerEditor(
        open = showDisappearingPicker,
        currentSecs = controller.group.disappearingMessageSecs,
        editable = disappearingTimerEditable(inputs.canEdit, mutationsBlocked),
        identity = inputs.ownIdentity,
        resetKeys = arrayOf(controller, appState.activeAccountRef, appState.runtimeGeneration),
        onDismiss = { showDisappearingPicker = false },
        onApply = { secs ->
            actions.runMutation(
                action = GroupMutationAction.DisappearingMessages,
                mutation = { controller.updateMessageRetention(secs.toULong()) },
            )
        },
    )
    if (accountDevicesConfirmOpen) {
        GroupAccountDevicesConfirmDialog(
            identity = inputs.ownIdentity,
            enabled =
                !mutationsBlocked &&
                    actingMemberHex != null &&
                    controller.isSelfAdmin &&
                    controller.accountDevices.confirmedForVisit &&
                    inputs.accountDevicesReadiness?.activation == AccountDevicesActivationFfi.ELIGIBLE,
            onConfirm = {
                accountDevicesConfirmOpen = false
                actions.runMutation(
                    action = GroupMutationAction.EnableAccountDevices,
                    mutation = { controller.enableAccountDevices() },
                )
            },
            onDismiss = { accountDevicesConfirmOpen = false },
        )
    }
    if (disbandConfirmOpen) {
        val request = remember(controller) { Any() }
        GroupDisbandConfirmDialog(
            ownerKey = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration) to request,
            identity = inputs.ownIdentity,
            enabled = !mutationsBlocked && actingMemberHex != null,
            onConfirm = {
                disbandConfirmOpen = false
                actions.runMutation(
                    action = GroupMutationAction.Disband,
                    mutation = { controller.disbandGroup() },
                )
            },
            onDismiss = { disbandConfirmOpen = false },
        )
    }
}
