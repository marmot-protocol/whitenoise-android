@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.deleteGroupLocal
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.offersLocalAbandonment
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Isolated bottom danger zone for personal exit and device-local destructive actions:
 * Leave, Reset / Delete from this device, and local Delete for departed or retired chats.
 */
private data class GroupDetailsDangerVisibility(
    val showLeave: Boolean,
    val showDelete: Boolean,
    val showReset: Boolean,
) {
    val anyVisible: Boolean get() = showLeave || showDelete || showReset
}

private fun resolveDangerVisibility(inputs: GroupDetailsOverviewInputs): GroupDetailsDangerVisibility {
    val controller = inputs.sheets.controller
    val retired = controller.group.isRetired
    val showLeave = controller.isSelfMember && !controller.showsBlockedLeave && !retired
    val showDelete =
        !inputs.readOnlyInvite &&
            !(controller.isSelfMember && !retired) &&
            (controller.membersVerified || retired)
    // For healthy active groups, device-only reset lives in Group management to keep Layer 1 focused on Leave.
    // On DMs or whenever Leave is unavailable, blocked, or the roster failed to load, surface Reset/Abandon directly.
    val rosterBroken =
        controller.memberRosterState == GroupRosterLoadState.FAILED ||
            controller.memberRosterState == GroupRosterLoadState.INCONSISTENT
    val showReset =
        controller.group.offersLocalAbandonment() &&
            (inputs.sheets.isDm || !showLeave || inputs.groupTerminal || rosterBroken)
    return GroupDetailsDangerVisibility(showLeave = showLeave, showDelete = showDelete, showReset = showReset)
}

@Composable
internal fun GroupDetailsDangerGroup(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val visibility = resolveDangerVisibility(inputs)
    if (!visibility.anyVisible) return
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val deleteOwnerKey = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    var deleteConfirmOpen by remember(deleteOwnerKey) { mutableStateOf(false) }
    val deleteEnabled = !mutationsBlocked && (isDm || inputs.sheets.review.actingMemberHex != null)
    val deleteInProgress = activeMutation?.action == GroupMutationAction.Delete
    val currentDeleteAllowed by rememberUpdatedState(deleteEnabled && !deleteInProgress)
    GroupDetailsDangerRowsCard(
        inputs = inputs,
        actions = actions,
        visibility = visibility,
        activeMutation = activeMutation,
        deleteEnabled = deleteEnabled,
        deleteInProgress = deleteInProgress,
        onOpenDeleteConfirm = { deleteConfirmOpen = true },
    )
    if (deleteConfirmOpen && visibility.showDelete) {
        LocalDeleteConfirmDialog(
            ownerKey = deleteOwnerKey,
            isDm = isDm,
            enabled = deleteEnabled,
            identity = inputs.ownIdentity,
            onDismiss = { deleteConfirmOpen = false },
            onConfirm = {
                if (deleteConfirmOpen) {
                    deleteConfirmOpen = false
                    if (currentDeleteAllowed) {
                        actions.runMutation(
                            action = GroupMutationAction.Delete,
                            mutation = { controller.deleteGroupLocal() },
                            onSuccess = inputs.sheets.onLeft,
                        )
                    }
                }
            },
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun GroupDetailsDangerRowsCard(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    visibility: GroupDetailsDangerVisibility,
    activeMutation: ActiveGroupMutation?,
    deleteEnabled: Boolean,
    deleteInProgress: Boolean,
    onOpenDeleteConfirm: () -> Unit,
) {
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val groupTerminal = inputs.groupTerminal
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField).testTag("chat_info.danger"),
    ) {
        if (visibility.showLeave) {
            leaveDangerRow(
                isDm = isDm,
                enabled = !mutationsBlocked && controller.membersLoaded && !groupTerminal,
                inProgress = activeMutation?.action == GroupMutationAction.Leave,
                onClick = { actions.requestLeave(controller.title(inputs.groupTitleCopy)) },
            )
        }
        if (visibility.showDelete) {
            localDeleteDangerRow(
                isDm = isDm,
                enabled = deleteEnabled,
                inProgress = deleteInProgress,
                onClick = onOpenDeleteConfirm,
            )
        }
        if (visibility.showReset) {
            resetDangerRow(
                isDm = isDm,
                enabled = !mutationsBlocked,
                inProgress = activeMutation?.action == GroupMutationAction.Reset,
                onClick = actions::reviewAbandonment,
            )
        }
    }
}

private fun SettingsGroupScope.leaveDangerRow(
    isDm: Boolean,
    enabled: Boolean,
    inProgress: Boolean,
    onClick: () -> Unit,
) {
    row("leave") { rowContext ->
        SettingsAction(
            context = rowContext,
            title = stringResource(if (isDm) R.string.leave_chat else R.string.leave_group),
            onClick = onClick,
            enabled = enabled,
            destructive = true,
            leading = { DangerLeading(icon = R.drawable.ic_logout, inProgress = inProgress) },
        )
    }
}

private fun SettingsGroupScope.localDeleteDangerRow(
    isDm: Boolean,
    enabled: Boolean,
    inProgress: Boolean,
    onClick: () -> Unit,
) {
    val label = if (isDm) R.string.chat_row_action_delete_chat else R.string.chat_row_action_delete_group
    row("local_delete") { rowContext ->
        SettingsAction(
            context = rowContext,
            title = stringResource(label),
            onClick = onClick,
            enabled = enabled,
            destructive = true,
            leading = { DangerLeading(icon = R.drawable.ic_delete, inProgress = inProgress) },
        )
    }
}

internal fun SettingsGroupScope.resetDangerRow(
    isDm: Boolean,
    enabled: Boolean,
    inProgress: Boolean,
    onClick: () -> Unit,
) {
    row("reset") { rowContext ->
        SettingsAction(
            context = rowContext,
            title = stringResource(groupAbandonmentActionLabel(isDm)),
            subtitle =
                stringResource(
                    if (isDm) R.string.chat_abandon_device_only_subtitle else R.string.group_reset_device_only_subtitle,
                ),
            onClick = onClick,
            modifier = Modifier.testTag(if (isDm) "chat_info.abandon" else "chat_info.reset"),
            enabled = enabled,
            destructive = true,
            leading = {
                DangerLeading(
                    icon = if (isDm) R.drawable.ic_person_remove else R.drawable.ic_restart_alt,
                    inProgress = inProgress,
                )
            },
        )
    }
}

@Composable
private fun LocalDeleteConfirmDialog(
    ownerKey: Any,
    isDm: Boolean,
    enabled: Boolean,
    identity: (@Composable () -> Unit)?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val request = remember(ownerKey) { Any() }
    val dialogTitle = if (isDm) R.string.delete_chat_dialog_title else R.string.delete_group_dialog_title
    val dialogMessage = if (isDm) R.string.delete_chat_dialog_message else R.string.delete_group_dialog_message
    ConfirmDialog(
        ownerKey = ownerKey to request,
        title = stringResource(dialogTitle),
        message = stringResource(dialogMessage),
        confirmLabel = stringResource(R.string.delete_group_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = true,
        identity = identity.takeUnless { isDm },
        confirmEnabled = enabled,
    )
}
