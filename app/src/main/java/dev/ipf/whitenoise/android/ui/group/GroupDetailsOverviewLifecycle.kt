package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.acknowledgeDisbandFailure
import dev.ipf.whitenoise.android.state.deleteGroupLocal
import dev.ipf.whitenoise.android.state.disbandGroup
import dev.ipf.whitenoise.android.state.enableAccountDevices
import dev.ipf.whitenoise.android.state.enableGroupDisbanding
import dev.ipf.whitenoise.android.state.offersLocalAbandonment
import dev.ipf.whitenoise.android.state.setArchived
import dev.ipf.whitenoise.android.ui.chats.ChatFolderPickerSheet
import dev.ipf.whitenoise.android.ui.settings.DiagnosticRow
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The overview's lifecycle groups, danger zone and developer panels. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsOverviewLifecycle(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    folderNames: List<Pair<ChatFolder, Boolean>>,
    chatIdLower: String,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val subScreens = inputs.sheets.subScreens
    val isDm = inputs.sheets.isDm
    val onLeft = inputs.sheets.onLeft
    var showFolderCreate by inputs.sheets.showFolderCreateState
    var showTransferAdmin by inputs.sheets.review.showTransferAdminState
    var transferThenLeaveName by inputs.sheets.review.transferThenLeaveNameState
    val activeMutation by inputs.sheets.activeMutationState
    var pendingConfirm by inputs.sheets.review.pendingReview
    val actingMemberHex = inputs.sheets.review.actingMemberHex
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val canEdit = inputs.canEdit
    val readOnlyInvite = inputs.readOnlyInvite
    val groupTerminal = inputs.groupTerminal
    val groupTitleCopy = inputs.groupTitleCopy
    val ownIdentity = inputs.ownIdentity
    var disbandConfirmOpen by inputs.disbandConfirmOpenState
    var accountDevicesConfirmOpen by inputs.accountDevicesConfirmOpenState
    val accountDevicesReadiness = inputs.accountDevicesReadiness
    var showFolderPicker by inputs.pickers.showFolderPickerState
    val transcriptSave = inputs.developer.transcriptSave
    val transcriptExportInFlight by inputs.developer.transcriptExportInFlightState
    val pendingTranscriptShareFile by inputs.developer.pendingTranscriptShareFileState
    val mlsState by inputs.developer.mlsStateState
    val mlsLoading by inputs.developer.mlsLoadingState
    val pushDebugInfo by inputs.developer.pushDebugInfoState
    val pushDebugLoading by inputs.developer.pushDebugLoadingState
    // Rows shared by the DM technical group and the group lifecycle group.

    /** Add to Folder row. */
    fun SettingsGroupScope.folderRow() {
        row("folders") { rowContext ->
            SettingsLink(
                context = rowContext,
                title = stringResource(R.string.chat_list_action_add_to_folder),
                onClick = { showFolderPicker = true },
                modifier = Modifier.testTag("chat_info.folders"),
                leading = { SettingsLeadingIcon(R.drawable.ic_add) },
            )
        }
    }

    /** Archive / Unarchive row. */
    fun SettingsGroupScope.archiveRow() {
        if (!readOnlyInvite) {
            row("archive") { rowContext ->
                SettingsAction(
                    context = rowContext,
                    title =
                        stringResource(
                            if (controller.presentedArchived) {
                                R.string.unarchive_chat
                            } else {
                                R.string.archive_chat
                            },
                        ),
                    onClick = {
                        actions.runMutation(
                            action = GroupMutationAction.Archive,
                            mutation = { controller.setArchived(!controller.presentedArchived) },
                        )
                    },
                    enabled = !mutationsBlocked,
                    leading = {
                        DangerLeading(
                            icon =
                                if (controller.presentedArchived) {
                                    R.drawable.ic_unarchive
                                } else {
                                    R.drawable.ic_archive
                                },
                            inProgress = activeMutation?.action == GroupMutationAction.Archive,
                        )
                    },
                )
            }
        }
    }

    /** Leave row. */
    fun SettingsGroupScope.leaveRow() {
        if (controller.isSelfMember && !controller.showsBlockedLeave) {
            row("leave") { rowContext ->
                SettingsAction(
                    context = rowContext,
                    title = stringResource(if (isDm) R.string.leave_chat else R.string.leave_group),
                    // Leave is refused for disbanding/terminal groups; local delete below is the
                    // exit for a dead group.
                    onClick = { actions.requestLeave(controller.title(groupTitleCopy)) },
                    enabled = !mutationsBlocked && controller.membersLoaded && !groupTerminal,
                    destructive = true,
                    leading = {
                        DangerLeading(
                            icon = R.drawable.ic_logout,
                            inProgress = activeMutation?.action == GroupMutationAction.Leave,
                        )
                    },
                )
            }
        }
    }

    /** Developer-only transcript and transport diagnostics. */
    @Composable
    fun developerPanels() {
        if (!appState.developerMode) return
        Column(
            Modifier.padding(top = WhiteNoiseSpacing.Related),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            ConversationTranscriptActions(
                shareInFlight = transcriptExportInFlight,
                saveInFlight = transcriptSave.busy,
                sharePending = pendingTranscriptShareFile != null,
                accountAvailable = appState.activeAccountRef != null,
                onShare = { actions.exportTranscript() },
                onSave = {
                    if (!transcriptExportInFlight && pendingTranscriptShareFile == null) {
                        transcriptSave.save()
                    }
                },
            )

            DeveloperInfoPanel(title = stringResource(R.string.mls)) {
                when {
                    mlsLoading ->
                        Text(
                            stringResource(R.string.loading_mls_state),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    mlsState == null ->
                        Text(
                            stringResource(R.string.mls_state_unavailable),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    else -> {
                        val state = requireNotNull(mlsState)
                        DiagnosticRow(
                            stringResource(R.string.group_id),
                            IdentityFormatter.short(state.groupIdHex),
                            copyValue = state.groupIdHex,
                        )
                        DiagnosticRow(stringResource(R.string.epoch), state.epoch.toString())
                        DiagnosticRow(
                            stringResource(R.string.mls_members),
                            state.memberCount.toString(),
                        )
                        DiagnosticRow(
                            stringResource(R.string.required_components),
                            state.requiredAppComponents.joinToString(", "),
                        )
                    }
                }
            }

            PushDeliveryDebugSection(
                info = pushDebugInfo,
                loading = pushDebugLoading,
                appState = appState,
            )
        }
    }

    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Section).testTag("chat_info.technical"),
    ) {
        row("relays") { rowContext ->
            val relayCount = groupRelayDisplayList(controller.group.relays).size
            SettingsLink(
                context = rowContext,
                title = stringResource(groupRelaysTitleRes(isDm)),
                routeKey = "relays",
                explanation = stringResource(R.string.explanation_chat_info_relays),
                onClick = { subScreens.open(ChatDetailsDestination.Relays) },
                modifier = Modifier.testTag("chat_info.relays"),
                subtitle = pluralStringResource(R.plurals.chat_relay_count, relayCount, relayCount),
                leading = { SettingsLeadingIcon(R.drawable.ic_tune) },
            )
        }
        if (isDm) {
            row("developer_tools") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.developer_tools),
                    routeKey = "group-info",
                    onClick = { subScreens.open(ChatDetailsDestination.GroupInfo) },
                    modifier = Modifier.testTag("chat_info.developer_tools"),
                    leading = {
                        SettingsLeadingIcon(R.drawable.ic_bug_report)
                    },
                )
            }
            folderRow()
            archiveRow()
            leaveRow()
        }
    }
    if (isDm) developerPanels()

    // Danger zone (#416): leave routes through requestLeave so the
    // sole-admin and sole-member cases get their own confirm copy. On
    // failure the controller's lastMutationError surfaces inline here
    // (in addition to the snackbar) so the user can retry in place.
    Column(Modifier.padding(top = WhiteNoiseSpacing.Section)) {
        val selfMember =
            controller.members.firstOrNull {
                GroupProjector.isActiveAccountMember(
                    it,
                    activeAccountIdHex,
                )
            }
        if (!isDm) {
            SettingsGroup(modifier = Modifier.testTag("chat_info.lifecycle")) {
                folderRow()
                if (canEdit) {
                    row("transfer_admin") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.transfer_admin),
                            explanation = stringResource(R.string.explanation_chat_info_transfer_admin),
                            onClick = {
                                transferThenLeaveName = null
                                showTransferAdmin = true
                            },
                            modifier = Modifier.testTag("chat_info.transfer_admin"),
                            enabled =
                                !mutationsBlocked && controller.transferAdminCandidates().isNotEmpty(),
                            leading = {
                                SettingsLeadingIcon(R.drawable.ic_swap_vert)
                            },
                        )
                    }
                }
                if (canEdit && selfMember != null) {
                    row("step_down") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.step_down_as_admin),
                            explanation = stringResource(R.string.explanation_chat_info_step_down),
                            onClick = {
                                pendingConfirm =
                                    if (controller.isSoleAdminWithOtherMembers) {
                                        DetailsConfirm.StepDownSoleAdmin
                                    } else {
                                        DetailsConfirm.StepDownAdmin(selfMember)
                                    }
                            },
                            enabled = !mutationsBlocked,
                            leading = {
                                DangerLeading(
                                    icon = R.drawable.ic_admin_panel_settings,
                                    inProgress =
                                        activeMutation?.action == GroupMutationAction.SelfDemoteAdmin,
                                )
                            },
                        )
                    }
                }
                archiveRow()
                if (controller.isSelfMember) {
                    groupDisbandRows(
                        management = controller.managementState,
                        enabled = !mutationsBlocked,
                        enableInProgress =
                            activeMutation?.action == GroupMutationAction.EnableDisbanding,
                        disbandInProgress = activeMutation?.action == GroupMutationAction.Disband,
                        onEnable = {
                            actions.runMutation(
                                action = GroupMutationAction.EnableDisbanding,
                                mutation = { controller.enableGroupDisbanding() },
                            )
                        },
                        onDisbandRequested = { disbandConfirmOpen = true },
                    )
                    groupAccountDevicesRows(accountDevicesReadiness, enabled = !mutationsBlocked) {
                        accountDevicesConfirmOpen = true
                    }
                }
                leaveRow()
            }
        }
        if (showFolderPicker) {
            ChatFolderPickerSheet(
                appState = appState,
                targetChatIds = listOf(chatIdLower),
                // Rule-matched membership is visible in the row above but
                // not toggleable here — the sheet edits manual membership
                // only, so it must say why a checked-looking folder shows
                // an unchecked box.
                ruleMatchedFolderIds =
                    folderNames
                        .filterNot { (_, manual) -> manual }
                        .mapTo(HashSet()) { (folder, _) -> folder.id },
                onCreateFolder = {
                    showFolderPicker = false
                    showFolderCreate = true
                },
                onDismiss = { showFolderPicker = false },
            )
        }
        if (!isDm && controller.isSelfMember) {
            GroupDisbandStatus(
                management = controller.managementState,
                onAcknowledgeFailure = {
                    actions.runMutation(
                        action = GroupMutationAction.Disband,
                        mutation = { controller.acknowledgeDisbandFailure() },
                    )
                },
            )
        }
        if (accountDevicesConfirmOpen) {
            GroupAccountDevicesConfirmDialog(
                identity = ownIdentity,
                enabled =
                    !mutationsBlocked &&
                        actingMemberHex != null &&
                        controller.isSelfAdmin &&
                        accountDevicesReadiness?.activation == AccountDevicesActivationFfi.ELIGIBLE,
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
                ownerKey =
                    Triple(
                        controller,
                        appState.activeAccountRef,
                        appState.runtimeGeneration,
                    ) to request,
                identity = ownIdentity,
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
        // A disbanded group has ended even while its roster still lists this account, and the shared
        // abandonment rule withdraws Reset there, so local deletion is its way out of Details.
        val disbanded = controller.group.disbanded
        GroupDetailsLocalDeleteControl(
            ownerKey = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration),
            identity = ownIdentity,
            isDm = isDm,
            readOnlyInvite = readOnlyInvite,
            isSelfMember = controller.isSelfMember && !disbanded,
            membersVerified = controller.membersVerified || disbanded,
            enabled = !mutationsBlocked && (isDm || actingMemberHex != null),
            inProgress = activeMutation?.action == GroupMutationAction.Delete,
            onDeleteConfirmed = {
                actions.runMutation(
                    action = GroupMutationAction.Delete,
                    mutation = { controller.deleteGroupLocal() },
                    onSuccess = onLeft,
                )
            },
        )
        GroupDetailsResetControl(
            isDm = isDm,
            offered = controller.group.offersLocalAbandonment(),
            enabled = !mutationsBlocked,
            inProgress = activeMutation?.action == GroupMutationAction.Reset,
            onRequest = actions::reviewAbandonment,
        )
    }

    if (!isDm) {
        SettingsGroup(
            modifier = Modifier.padding(top = WhiteNoiseSpacing.Section).testTag("chat_info.developer"),
        ) {
            row("developer_tools") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.developer_tools),
                    routeKey = "group-info",
                    onClick = { subScreens.open(ChatDetailsDestination.GroupInfo) },
                    modifier = Modifier.testTag("chat_info.developer_tools"),
                    leading = {
                        SettingsLeadingIcon(R.drawable.ic_bug_report)
                    },
                )
            }
        }
    }

    if (!isDm) developerPanels()
}
