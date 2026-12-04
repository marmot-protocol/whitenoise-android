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
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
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
internal fun GroupDetailsSheetInputs.GroupInfoRoute() {
    BackHandler { subScreens.close() }
    val titleCopy = rememberGroupTitleCopy()
    detailsRoute {
        GroupInfoScreen(
            groupIdHex = controller.group.groupIdHex,
            nostrGroupIdHex = controller.group.nostrGroupIdHex,
            memberCount = controller.presentedMemberCount,
            buildMemberList = {
                groupMemberListText(
                    groupTitle = controller.title(titleCopy, includePrivateNicknames = false),
                    members = controller.presentedMembers,
                    loadProfile = appState::loadUserProfile,
                    npubOf = appState::npubForDisplay,
                )
            },
            onBack = subScreens::close,
            canCopyMemberList = {
                subScreens.isActive(ChatDetailsDestination.GroupInfo) &&
                    controller.isCurrentGroupMutationOwner(appState, review.reviewRuntime) &&
                    !appState.appLock.screenVisible &&
                    !appState.appLock.evaluationPending
            },
        )
    }
}

/**
 * Read-only technical identifiers of the group, each copyable in full, and a readable member list built by
 * [buildMemberList] to copy; relays live on Group relays.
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
        }
    }
}

/** Copies every member's kind 0 name and npub under the chat title, one copy at a time. */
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
