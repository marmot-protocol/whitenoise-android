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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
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
    val diagnosticsOwner = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    val memberIds = controller.members.map { it.memberIdHex }
    val mls =
        rememberGroupMlsRead(
            owner = diagnosticsOwner to controller.group.groupIdHex,
            enabled = appState.developerMode,
            revision = controller.group.admins to memberIds,
            load = controller::groupMlsState,
        )
    var pushDebugInfo by remember(diagnosticsOwner) { mutableStateOf<GroupPushDebugInfoFfi?>(null) }
    var pushDebugLoading by remember(diagnosticsOwner) { mutableStateOf(false) }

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
        memberIds,
    ) {
        refreshPushDebugInfo()
    }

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
                            mls = mls,
                            encryptionStatus =
                                resolveChatEncryptionStatus(controller.group, controller.isSelfMember, mls.state),
                            pushDebugInfo = pushDebugInfo,
                            pushDebugLoading = pushDebugLoading,
                        )
                    }
                } else {
                    null
                },
        )
    }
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
    mls: GroupMlsRead,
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
    GroupMlsDiagnosticsPanel(mls, encryptionStatus)
    PushDeliveryDebugSection(
        info = pushDebugInfo,
        loading = pushDebugLoading,
        appState = appState,
    )
}

/** One MLS read for the chat on screen. It is loading until the first answer, which is null when the read failed. */
internal data class GroupMlsRead(
    val state: AppGroupMlsStateFfi? = null,
    val loading: Boolean = true,
)

/**
 * Reads MLS state while [enabled]. An answer belongs to its [owner], so another account, chat, group or runtime
 * starts again from loading and never receives an earlier one's late answer. A new [revision] reads the same chat
 * again behind the current answer.
 */
@Composable
internal fun rememberGroupMlsRead(
    owner: Any,
    enabled: Boolean,
    revision: Any,
    load: suspend () -> AppGroupMlsStateFfi?,
): GroupMlsRead {
    var read by remember(owner) { mutableStateOf(GroupMlsRead()) }
    LaunchedEffect(owner, enabled, revision) {
        if (enabled) read = GroupMlsRead(load(), loading = false)
    }
    return read
}

/** Says how the chat is encrypted first, then lists the MLS facts that support asks for. */
@Composable
internal fun GroupMlsDiagnosticsPanel(
    mls: GroupMlsRead,
    encryptionStatus: ChatEncryptionStatus?,
) {
    DeveloperInfoPanel(title = stringResource(R.string.mls)) {
        ChatEncryptionFact(chatEncryptionLabel(mls.loading, encryptionStatus))
        if (!mls.loading) MlsTechnicalDetails(mls.state)
    }
}

/** Exact MLS identifiers and counts. A failed read says so, because then there is nothing to copy. */
@Composable
private fun MlsTechnicalDetails(mlsState: AppGroupMlsStateFfi?) {
    Text(
        stringResource(R.string.setup_technical_details),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Related).semantics { heading() },
    )
    if (mlsState == null) {
        Text(stringResource(R.string.mls_state_unavailable), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    DiagnosticRow(
        stringResource(R.string.group_id),
        IdentityFormatter.short(mlsState.groupIdHex),
        copyValue = mlsState.groupIdHex,
    )
    DiagnosticRow(stringResource(R.string.epoch), mlsState.epoch.toString())
    DiagnosticRow(stringResource(R.string.mls_members), mlsState.memberCount.toString())
    MlsRequiredComponentsSection(mlsState.requiredAppComponents)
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
