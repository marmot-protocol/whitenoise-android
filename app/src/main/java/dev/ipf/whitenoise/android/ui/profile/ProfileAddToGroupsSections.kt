package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupPickerLoadState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.newchat.FlowSearchField
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMembersReviewDialog
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupReviewDestinationRoles
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.groupReviewAddMembersLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectedFilter
import dev.ipf.whitenoise.android.ui.common.rememberChatListGroupAvatar
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Header copy, availability state, search box, and Selected filter for the Add-to-groups picker. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ProfileAddToGroupsHeader(
    targetName: String,
    loadState: ProfileGroupPickerLoadState,
    hasGroups: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    selectedCount: Int,
    showingSelected: Boolean,
    onShowSelected: (Boolean) -> Unit,
    onRetry: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        EmojiLabel(
            stringResource(R.string.profile_add_to_groups_title, targetName),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        EmojiLabel(
            stringResource(R.string.profile_add_to_groups_description, targetName),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        if (loadState != ProfileGroupPickerLoadState.READY) {
            ProfileGroupPickerPendingState(loadState, onRetry)
        } else if (!hasGroups) {
            Text(
                stringResource(R.string.profile_no_addable_groups),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
            )
        }
        if (hasGroups) {
            FlowSearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = stringResource(R.string.forward_search_chats),
                modifier = Modifier.padding(horizontal = Dimens.spaceLg),
            )
            WhiteNoiseSelectedFilter(
                selectedCount = selectedCount,
                showingSelected = showingSelected,
                onShowSelected = onShowSelected,
                tagPrefix = "profile.add_groups.filter",
            )
        }
    }
}

/** Confirms adding [target] to [targets] with an optional per-group Admin switch. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ProfileAddToGroupsReview(
    appState: WhiteNoiseAppState,
    target: RecipientSearch.Candidate,
    targets: List<ChatListItem>,
    busy: Boolean,
    adminGroupIds: Set<String>,
    onAdminChange: (groupId: String, admin: Boolean) -> Unit,
    onConfirm: (List<ProfileGroupInviteTarget>) -> Unit,
    onDismiss: () -> Unit,
) {
    val groupTitleCopy = rememberGroupTitleCopy()
    val reviewGroups =
        targets.map { item ->
            val avatar = rememberChatListGroupAvatar(appState, item)
            MemberReviewGroup(
                item.group.groupIdHex,
                chatListItemDisplayTitle(item, appState, groupTitleCopy),
                avatar.pictureUrl,
                avatar.image,
                groupAnimation = avatar.groupAnimation,
                colorSeed = item.avatarColorSeed,
                permission = avatar.permission,
            )
        }
    GroupMembersReviewDialog(
        appState = appState,
        groups = reviewGroups,
        members = listOf(target),
        busy = busy,
        confirmLabel = stringResource(groupReviewAddMembersLabel(1)),
        destinationRoles = GroupReviewDestinationRoles(adminGroupIds, onAdminChange),
        onConfirm = {
            onConfirm(
                reviewGroups.map { group ->
                    ProfileGroupInviteTarget(
                        groupIdHex = group.id,
                        title = group.name,
                        makeAdmin = group.id in adminGroupIds,
                    )
                },
            )
        },
        onDismiss = onDismiss,
    )
}
