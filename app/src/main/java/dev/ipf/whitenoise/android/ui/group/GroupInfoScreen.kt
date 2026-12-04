@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.CopyableValueRow
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** Test tag of the developer row that copies the member list as CSV. */
internal const val GROUP_INFO_COPY_MEMBERS_CSV_TAG = "group_info.copy_members_csv"

/** The chat's developer tools above the details list, closing back to it. */
@Composable
internal fun GroupDetailsSheetInputs.GroupInfoRoute() {
    BackHandler { subScreens.close() }
    detailsRoute {
        GroupInfoScreen(
            groupIdHex = controller.group.groupIdHex,
            nostrGroupIdHex = controller.group.nostrGroupIdHex,
            memberCount = controller.presentedMemberCount,
            buildMembersCsv = {
                groupMembersCsv(
                    groupTitle = conversationTitle,
                    members = controller.presentedMembers,
                    loadProfile = appState::loadUserProfile,
                    npubOf = appState::npubForDisplay,
                )
            },
            onBack = subScreens::close,
        )
    }
}

/**
 * Read-only technical identifiers of the group, each copyable in full, and a copy of the member list as CSV built by
 * [buildMembersCsv]; relays live on Group relays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupInfoScreen(
    groupIdHex: String,
    nostrGroupIdHex: String,
    memberCount: Int,
    buildMembersCsv: suspend () -> String,
    onBack: () -> Unit,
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
            GroupMembersExportGroup(memberCount, buildMembersCsv, clipboard)
        }
    }
}

/** Copies every member's kind 0 name, display name and npub under the chat title, one export at a time. */
@Composable
private fun GroupMembersExportGroup(
    memberCount: Int,
    buildMembersCsv: suspend () -> String,
    clipboard: ClipboardCopier,
) {
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.members))
    SettingsGroup(destination = "group-info", surface = "group-members-export") {
        row("copy_members_csv") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.copy_members_csv),
                subtitle = pluralStringResource(R.plurals.copy_members_csv_detail, memberCount, memberCount),
                onClick = {
                    if (!exporting) {
                        exporting = true
                        scope.launch {
                            try {
                                clipboard.copy(buildMembersCsv(), label = "members.csv")
                            } finally {
                                exporting = false
                            }
                        }
                    }
                },
                enabled = memberCount > 0 && !exporting,
                modifier = Modifier.testTag(GROUP_INFO_COPY_MEMBERS_CSV_TAG),
                leading = { DangerLeading(R.drawable.ic_content_copy, inProgress = exporting) },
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
