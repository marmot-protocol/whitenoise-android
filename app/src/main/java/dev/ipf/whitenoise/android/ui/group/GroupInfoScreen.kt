@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupPushDebugInfoFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.CopyableValueRow
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.DiagnosticRow
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Test tag of the developer row that copies the member list. */
internal const val GROUP_INFO_COPY_MEMBER_LIST_TAG = "group_info.copy_member_list"

/** The chat's developer tools above the details list, closing back to it. */
@Composable
internal fun GroupDetailsSheetInputs.GroupInfoRoute(
    developer: GroupDetailsDeveloperInputs? = null,
    actions: GroupDetailsActions? = null,
) {
    BackHandler { subScreens.close() }
    val diagnostics = rememberGroupInfoDiagnostics(controller, appState)
    val mlsState = diagnostics.mlsState
    val encryptionStatus = resolveChatEncryptionStatus(controller.group, controller.isSelfMember, mlsState)

    detailsRoute {
        GroupInfoScreen(
            groupIdHex = controller.group.groupIdHex,
            nostrGroupIdHex = controller.group.nostrGroupIdHex,
            memberCount = controller.presentedMemberCount,
            buildMemberList = { buildGroupMemberListCsv(appState, controller) },
            onBack = subScreens::close,
            canCopyMemberList = {
                subScreens.isActive(ChatDetailsDestination.GroupInfo) &&
                    controller.isCurrentGroupMutationOwner(appState, review.reviewRuntime) &&
                    !appState.appLock.screenVisible &&
                    !appState.appLock.evaluationPending
            },
            developerDiagnostics =
                if (developer != null && actions != null) {
                    {
                        developerPanels(
                            appState = appState,
                            developer = developer,
                            actions = actions,
                            mlsState = mlsState,
                            mlsLoading = diagnostics.mlsLoading,
                            encryptionStatus = encryptionStatus,
                            pushDebugInfo = diagnostics.pushDebugInfo,
                            pushDebugLoading = diagnostics.pushDebugLoading,
                        )
                    }
                } else {
                    null
                },
        )
    }
}

/** Developer-mode MLS/push diagnostics for one controller, cleared whenever its owner changes. */
private class GroupInfoDiagnostics(
    val mlsState: AppGroupMlsStateFfi?,
    val mlsLoading: Boolean,
    val pushDebugInfo: GroupPushDebugInfoFfi?,
    val pushDebugLoading: Boolean,
)

/** Reads MLS and push diagnostics concurrently while Developer mode is on; owner changes reset both. */
@Composable
private fun rememberGroupInfoDiagnostics(
    controller: dev.ipf.whitenoise.android.state.ConversationController,
    appState: WhiteNoiseAppState,
): GroupInfoDiagnostics {
    val diagnosticsOwner = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    var mlsState by remember(diagnosticsOwner) { mutableStateOf<AppGroupMlsStateFfi?>(null) }
    var mlsLoading by remember(diagnosticsOwner) { mutableStateOf(false) }
    var pushDebugInfo by remember(diagnosticsOwner) { mutableStateOf<GroupPushDebugInfoFfi?>(null) }
    var pushDebugLoading by remember(diagnosticsOwner) { mutableStateOf(false) }

    suspend fun refreshMlsDetails() {
        if (!appState.developerMode) return
        mlsLoading = true
        try {
            mlsState = controller.groupMlsState()
        } finally {
            mlsLoading = false
        }
    }

    suspend fun refreshPushDebugInfo() {
        if (!appState.developerMode) return
        pushDebugLoading = true
        try {
            pushDebugInfo = controller.groupPushDebugInfo()
        } finally {
            pushDebugLoading = false
        }
    }

    LaunchedEffect(
        diagnosticsOwner,
        appState.developerMode,
        controller.group.groupIdHex,
        controller.group.admins,
        controller.members.map { it.memberIdHex },
    ) {
        runDetailsRefreshesConcurrently(::refreshMlsDetails, ::refreshPushDebugInfo)
    }
    return GroupInfoDiagnostics(mlsState, mlsLoading, pushDebugInfo, pushDebugLoading)
}

/**
 * Read-only technical identifiers of the group, each copyable in full, the member list CSV built by
 * [buildMemberList] to copy, and optional developer-mode transcript/MLS/push diagnostics; relays live on Group relays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupInfoScreen(
    groupIdHex: String,
    nostrGroupIdHex: String,
    memberCount: Int,
    buildMemberList: suspend () -> String,
    onBack: () -> Unit,
    canCopyMemberList: () -> Boolean = { true },
    developerDiagnostics: (@Composable () -> Unit)? = null,
) {
    val clipboard = rememberClipboardCopier()
    SettingsScaffold(title = stringResource(R.string.developer_tools), onBack = onBack) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .whiteNoiseVerticalScroll(rememberScrollState())
                    .padding(bottom = WhiteNoiseSpacing.Section),
        ) {
            GroupIdentifierGroup(groupIdHex, nostrGroupIdHex, clipboard)
            GroupMemberListGroup(memberCount, buildMemberList, canCopyMemberList, clipboard)
            developerDiagnostics?.invoke()
        }
    }
}

/** Developer-only transcript and transport diagnostics rendered inside Developer tools. */
@Composable
private fun developerPanels(
    appState: WhiteNoiseAppState,
    developer: GroupDetailsDeveloperInputs,
    actions: GroupDetailsActions,
    mlsState: AppGroupMlsStateFfi?,
    mlsLoading: Boolean,
    encryptionStatus: ChatEncryptionStatus?,
    pushDebugInfo: GroupPushDebugInfoFfi?,
    pushDebugLoading: Boolean,
) {
    if (!appState.developerMode) return
    val transcriptExportInFlight by developer.transcriptExportInFlightState
    SettingsSection(stringResource(R.string.chat_transcript_section))
    ConversationTranscriptActions(
        shareInFlight = transcriptExportInFlight,
        saveInFlight = developer.transcriptSave.busy,
        accountAvailable = appState.activeAccountRef != null,
        onShare = { actions.exportTranscript() },
        onSave = {
            if (!transcriptExportInFlight) {
                developer.transcriptSave.save()
            }
        },
    )
    GroupMlsDiagnosticsPanel(mlsState, mlsLoading, encryptionStatus)
    PushDeliveryDebugSection(
        info = pushDebugInfo,
        loading = pushDebugLoading,
        appState = appState,
    )
}

/** Test tag of the plain-language Chat encryption row that leads the MLS panel (#5957). */
internal const val MLS_CHAT_ENCRYPTION_TAG = "group_info.mls_chat_encryption"

/**
 * The MLS diagnostics panel: the proven chat encryption status first in plain language, then the
 * technical identifiers (group, epoch, members, required components) for support. The status
 * reuses Chat/Group Info's [resolveChatEncryptionStatus] on this panel's own MLS read, so the
 * confirmed labels always agree; while loading it reads Loading, and whenever no quantum-safe
 * state is proven (#5558 owns the active-suite classification) it reads Status unavailable
 * rather than guessing standard encryption.
 */
@Composable
internal fun GroupMlsDiagnosticsPanel(
    mlsState: AppGroupMlsStateFfi?,
    mlsLoading: Boolean,
    encryptionStatus: ChatEncryptionStatus? = null,
) {
    DeveloperInfoPanel(title = stringResource(R.string.mls)) {
        DiagnosticRow(
            label = stringResource(R.string.chat_encryption_label),
            value =
                when {
                    mlsLoading -> stringResource(R.string.chat_encryption_loading)
                    encryptionStatus == null -> stringResource(R.string.chat_encryption_status_unavailable)
                    else -> stringResource(encryptionStatus.titleRes)
                },
            modifier = Modifier.testTag(MLS_CHAT_ENCRYPTION_TAG),
        )
        encryptionStatus?.subtitleRes?.let { subtitle ->
            if (!mlsLoading) {
                Text(
                    stringResource(subtitle),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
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
                Text(
                    stringResource(R.string.mls_technical_details),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DiagnosticRow(
                    stringResource(R.string.group_id),
                    IdentityFormatter.short(mlsState.groupIdHex),
                    copyValue = mlsState.groupIdHex,
                )
                DiagnosticRow(stringResource(R.string.epoch), mlsState.epoch.toString())
                DiagnosticRow(stringResource(R.string.mls_members), mlsState.memberCount.toString())
                Text(
                    stringResource(R.string.mls_required_components_explanation),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MlsRequiredComponentsSection(mlsState.requiredAppComponents)
            }
        }
    }
}

/** Copies the member list CSV with every member's npub, kind 0 names and admin flag, one copy at a time. */
@Composable
private fun GroupMemberListGroup(
    memberCount: Int,
    buildMemberList: suspend () -> String,
    canCopyMemberList: () -> Boolean,
    clipboard: ClipboardCopier,
) {
    val scope = rememberCoroutineScope()
    var copying by remember { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.members))
    SettingsGroup(destination = "group-info", surface = "group-member-list") {
        row("copy_member_list") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.copy_member_list),
                subtitle = pluralStringResource(R.plurals.copy_member_list_detail, memberCount, memberCount),
                onClick = {
                    if (!copying && canCopyMemberList()) {
                        copying = true
                        scope.launch {
                            try {
                                val text = buildMemberList()
                                if (canCopyMemberList()) clipboard.copy(text, label = "Member list")
                            } finally {
                                copying = false
                            }
                        }
                    }
                },
                enabled = memberCount > 0 && !copying,
                modifier = Modifier.testTag(GROUP_INFO_COPY_MEMBER_LIST_TAG),
                leading = { DangerLeading(R.drawable.ic_content_copy, inProgress = copying) },
            )
        }
    }
}

/** Group and Nostr group ids with copy actions. */
@Composable
private fun GroupIdentifierGroup(
    groupIdHex: String,
    nostrGroupIdHex: String,
    clipboard: ClipboardCopier,
) {
    SettingsSection(stringResource(R.string.group_identifiers))
    SettingsPanel(destination = "group-info", surface = "group-identifiers") {
        Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.FormField)) {
            CopyableValueRow(
                label = stringResource(R.string.mls_group_id),
                value = groupIdHex,
                displayValue = IdentityFormatter.short(groupIdHex, prefix = 16, suffix = 12),
                clipboard = clipboard,
            )
            CopyableValueRow(
                label = stringResource(R.string.nostr_group_id),
                value = nostrGroupIdHex,
                displayValue = IdentityFormatter.short(nostrGroupIdHex, prefix = 16, suffix = 12),
                clipboard = clipboard,
            )
        }
    }
}

/** Builds the group's member-list CSV using cached profiles first and bounded concurrent fetches for misses. */
private suspend fun buildGroupMemberListCsv(
    appState: WhiteNoiseAppState,
    controller: dev.ipf.whitenoise.android.state.ConversationController,
): String {
    val group = controller.group
    return groupMemberListCsv(
        members = controller.presentedMembers,
        loadProfile = appState::loadUserProfile,
        npubOf = appState::npubForDisplay,
        isAdmin = { member -> GroupProjector.isAdmin(group, member) },
        cachedProfile = appState::userProfileCached,
    )
}

/** Runs two independent group-details refresh operations concurrently and awaits both. */
internal suspend fun runDetailsRefreshesConcurrently(
    first: suspend () -> Unit,
    second: suspend () -> Unit,
) {
    coroutineScope {
        val firstJob = async { first() }
        val secondJob = async { second() }
        firstJob.await()
        secondJob.await()
    }
}
