@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupPickerLoadState
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.profileAddableGroupsState
import dev.ipf.whitenoise.android.state.profilePromotableGroupsState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.ChatPickerRow
import dev.ipf.whitenoise.android.ui.chats.newchat.FlowSearchField
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMembersReviewDialog
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupReviewDestinationRoles
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.chats.newchat.groupReviewAddMembersLabel
import dev.ipf.whitenoise.android.ui.common.PreparedGroupAvatarContent
import dev.ipf.whitenoise.android.ui.common.VISIBLE_GROUP_AVATAR_LIMIT
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectedFilter
import dev.ipf.whitenoise.android.ui.common.rememberChatListGroupAvatar
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.rememberSelectedFilterState
import dev.ipf.whitenoise.android.ui.common.selectionConfirmLabel
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Shield
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

/** Defers addable-group projection until opened, then keeps it populated while the page animates out. */
@Composable
internal fun rememberProfileAddableGroupsState(
    appState: WhiteNoiseAppState,
    hex: String?,
    page: ProfileSheetPage,
    accountWide: ProfileAccountWideGroups,
): ProfileGroupPickerState {
    var opened by remember(hex) { mutableStateOf(false) }
    if (page == ProfileSheetPage.ADD_TO_GROUPS) opened = true
    return rememberProfileGroupPickerState(
        appState,
        hex.takeIf { opened },
        accountWide,
        WhiteNoiseAppState::profileAddableGroupsState,
    )
}

/**
 * Defers promotable-group projection until [ProfileSheetPage.GROUPS_HUB] or [ProfileSheetPage.MAKE_ADMIN]
 * opens, then keeps it populated while the page animates out.
 */
@Composable
internal fun rememberProfilePromotableGroupsState(
    appState: WhiteNoiseAppState,
    hex: String?,
    page: ProfileSheetPage,
    accountWide: ProfileAccountWideGroups,
): ProfileGroupPickerState {
    var opened by remember(hex) { mutableStateOf(false) }
    if (page == ProfileSheetPage.GROUPS_HUB || page == ProfileSheetPage.MAKE_ADMIN) opened = true
    return rememberProfileGroupPickerState(
        appState,
        hex.takeIf { opened },
        accountWide,
        WhiteNoiseAppState::profilePromotableGroupsState,
    )
}

/** Keyboard space is consumed outside the scaffold, matching the other full-screen creation routes. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ProfileAddToGroupsScreen(
    appState: WhiteNoiseAppState,
    target: RecipientSearch.Candidate,
    state: ProfileGroupPickerState,
    busy: Boolean,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onAdd: (List<ProfileGroupInviteTarget>) -> Unit,
    keyboardInsets: WindowInsets = WindowInsets.ime,
) {
    SettingsScaffold(
        title = stringResource(R.string.person_add_to_group),
        onBack = onClose,
        modifier = Modifier.windowInsetsPadding(keyboardInsets),
    ) {
        ProfileAddToGroupsContent(appState, target, state, busy, onClose, onRetry, onAdd)
    }
}

/** Keeps group choices scrollable while the selected-groups action stays reachable. */
@Composable
@Suppress("FunctionNaming", "LongMethod")
internal fun ProfileAddToGroupsContent(
    appState: WhiteNoiseAppState,
    target: RecipientSearch.Candidate,
    state: ProfileGroupPickerState,
    busy: Boolean,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onAdd: (List<ProfileGroupInviteTarget>) -> Unit,
) {
    val targetName = target.displayName
    val groups = state.groups
    val groupTitleCopy = rememberGroupTitleCopy()
    val selection = rememberProfileAddToGroupsSelection(appState, target.accountIdHex, groups)
    val selectedIds = selection.selectedIds
    val selectedGroups = selection.selectedGroups
    var adminGroupIds by remember(appState.activeAccountRef, appState.runtimeGeneration, target.accountIdHex) {
        mutableStateOf(emptySet<String>())
    }
    var confirmSelection by remember(appState.activeAccountRef, appState.runtimeGeneration, target.accountIdHex) {
        mutableStateOf<List<ChatListItem>?>(null)
    }
    var query by remember(appState.activeAccountRef, appState.runtimeGeneration, target.accountIdHex) {
        mutableStateOf("")
    }
    val titledGroups =
        remember(groups, groupTitleCopy) {
            groups.map { it to chatListItemDisplayTitle(it, appState, groupTitleCopy) }
        }
    var showSelectedFilter by rememberSelectedFilterState(
        appState.activeAccountRef,
        appState.runtimeGeneration,
        target.accountIdHex,
        selectedCount = selectedGroups.size,
        query = query,
    )
    // Selected (N) narrows the list to the picked groups; an emptied selection returns to the whole list.
    val showingSelected = showSelectedFilter && selectedGroups.isNotEmpty()
    val onlyIds = selectedIds.takeIf { showingSelected }
    val filteredGroups = remember(titledGroups, query, onlyIds) { profileGroupRows(titledGroups, query, onlyIds) }
    LaunchedEffect(groups) {
        val availableGroupIds = groups.mapTo(mutableSetOf()) { it.group.groupIdHex }
        adminGroupIds = adminGroupIds.intersect(availableGroupIds)
        confirmSelection =
            confirmSelection
                ?.filter { it.group.groupIdHex in availableGroupIds }
                ?.takeIf { it.isNotEmpty() }
    }
    PreparedGroupAvatarContent(
        appState,
        filteredGroups.take(VISIBLE_GROUP_AVATAR_LIMIT).mapNotNull { it.first.selectedAvatarAsset },
    ) {
        Column(
            Modifier.fillMaxSize().padding(bottom = 12.dp).testTag(PROFILE_ADD_TO_GROUPS_CONTENT_TAG),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WhiteNoiseLazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("profile.add_groups.list"),
            ) {
                item {
                    ProfileAddToGroupsHeader(
                        targetName = targetName,
                        loadState = state.loadState,
                        hasGroups = groups.isNotEmpty(),
                        query = query,
                        onQueryChange = { query = it },
                        selectedCount = selectedGroups.size,
                        showingSelected = showingSelected,
                        onShowSelected = { show ->
                            if (show) query = ""
                            showSelectedFilter = show
                        },
                        onRetry = onRetry,
                    )
                }
                if (groups.isNotEmpty() && filteredGroups.isEmpty()) {
                    item {
                        WhiteNoiseEmptyState(stringResource(R.string.no_matches))
                    }
                }
                items(filteredGroups, key = { (item, _) -> item.group.groupIdHex }) { (item, title) ->
                    val groupId = item.group.groupIdHex
                    ChatPickerRow(
                        appState = appState,
                        item = item,
                        title = title,
                        selected = groupId in selectedIds,
                        enabled = !busy,
                        onToggle = {
                            if (groupId in selectedIds) adminGroupIds = adminGroupIds - groupId
                            selection.toggle(groupId)
                        },
                    )
                }
            }
            ProfileAddToGroupsAction(
                state.loadState,
                groups.isEmpty(),
                selectedGroups.size,
                busy,
                onClose,
            ) { confirmSelection = selectedGroups }
        }
    }

    confirmSelection?.let { targets ->
        ProfileAddToGroupsReview(
            appState = appState,
            target = target,
            targets = targets,
            busy = busy,
            adminGroupIds = adminGroupIds,
            onAdminChange = { groupId, admin ->
                adminGroupIds = if (admin) adminGroupIds + groupId else adminGroupIds - groupId
            },
            onConfirm = { inviteTargets ->
                confirmSelection = null
                onAdd(inviteTargets)
            },
            onDismiss = { confirmSelection = null },
        )
    }
}

/** Holds O(1) selected-group lookup state and filtered selected rows for [ProfileAddToGroupsContent]. */
internal class ProfileAddToGroupsSelection(
    val selectedIds: Set<String>,
    val selectedGroups: List<ChatListItem>,
    val toggle: (String) -> Unit,
)

/** Remembers set-backed group selection and prunes IDs when available [groups] change. */
@Composable
internal fun rememberProfileAddToGroupsSelection(
    appState: WhiteNoiseAppState,
    targetAccountIdHex: String,
    groups: List<ChatListItem>,
): ProfileAddToGroupsSelection {
    val selectedIdsState =
        remember(appState.activeAccountRef, appState.runtimeGeneration, targetAccountIdHex) {
            mutableStateOf(emptySet<String>())
        }
    val selectedIds = selectedIdsState.value
    val selectedGroups =
        remember(groups, selectedIds) {
            groups.filter { it.group.groupIdHex in selectedIds }
        }
    LaunchedEffect(groups, selectedIdsState) {
        val available = groups.mapTo(HashSet(groups.size)) { it.group.groupIdHex }
        val current = selectedIdsState.value
        val pruned = current.filterTo(LinkedHashSet()) { it in available }
        if (pruned.size != current.size) selectedIdsState.value = pruned
    }
    return ProfileAddToGroupsSelection(
        selectedIds = selectedIds,
        selectedGroups = selectedGroups,
        toggle = { id ->
            val current = selectedIdsState.value
            selectedIdsState.value = if (id in current) current - id else current + id
        },
    )
}

/** Header copy, availability state, search box, and Selected filter for the Add-to-groups picker. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun ProfileAddToGroupsHeader(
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
private fun ProfileAddToGroupsReview(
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

/** [titledGroups] whose title contains [query], limited to [onlyIds] while the Selected filter narrows the list. */
private fun profileGroupRows(
    titledGroups: List<Pair<ChatListItem, String>>,
    query: String,
    onlyIds: Set<String>?,
): List<Pair<ChatListItem, String>> {
    val needle = query.trim()
    return titledGroups.filter { (item, title) ->
        (onlyIds == null || item.group.groupIdHex in onlyIds) &&
            (needle.isEmpty() || title.contains(needle, ignoreCase = true))
    }
}

/** Close when there is nothing to add to, otherwise the pinned Add to groups button carrying the selected count. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun ProfileAddToGroupsAction(
    loadState: ProfileGroupPickerLoadState,
    noGroups: Boolean,
    selectedCount: Int,
    busy: Boolean,
    onClose: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (noGroups && loadState == ProfileGroupPickerLoadState.READY) {
        TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
            Text(stringResource(R.string.close))
        }
    } else if (!noGroups) {
        WhiteNoiseCompactButton(
            onClick = onConfirm,
            enabled = selectedCount > 0 && !busy,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).testTag("profile.add_groups.action"),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                    strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                )
            } else {
                Icon(painterResource(R.drawable.ic_add), contentDescription = null)
            }
            Spacer(Modifier.width(8.dp))
            Text(
                selectionConfirmLabel(
                    stringResource(R.string.profile_add_to_groups_confirm_label),
                    selectedCount,
                ),
            )
        }
    }
}

/** Searchable picker of groups where [target] can be made an admin, with a confirmation before promoting. */
@Composable
@Suppress("FunctionNaming", "LongMethod")
internal fun ProfileMakeAdminContent(
    appState: WhiteNoiseAppState,
    targetName: String,
    target: RecipientSearch.Candidate,
    state: ProfileGroupPickerState,
    busy: Boolean,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onPromote: (ChatListItem) -> Unit,
) {
    val groups = state.groups
    val groupTitleCopy = rememberGroupTitleCopy()
    var selectedGroupId by remember(appState.activeAccountRef, appState.runtimeGeneration) {
        mutableStateOf<String?>(null)
    }
    var confirmGroupId by remember(appState.activeAccountRef, appState.runtimeGeneration, target.accountIdHex) {
        mutableStateOf<String?>(null)
    }
    var query by remember(appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf("") }
    val titledGroups =
        remember(groups, groupTitleCopy) {
            groups.map { it to chatListItemDisplayTitle(it, appState, groupTitleCopy) }
        }
    val filteredGroups =
        remember(titledGroups, query) {
            val needle = query.trim()
            if (needle.isEmpty()) {
                titledGroups
            } else {
                titledGroups.filter { (_, title) -> title.contains(needle, ignoreCase = true) }
            }
        }
    LaunchedEffect(groups) {
        if (groups.none { it.group.groupIdHex == selectedGroupId }) selectedGroupId = null
        if (groups.none { it.group.groupIdHex == confirmGroupId }) confirmGroupId = null
    }
    val selectedGroup = groups.firstOrNull { it.group.groupIdHex == selectedGroupId }
    PreparedGroupAvatarContent(
        appState,
        filteredGroups.take(VISIBLE_GROUP_AVATAR_LIMIT).mapNotNull { it.first.selectedAvatarAsset },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .testTag(PROFILE_MAKE_ADMIN_CONTENT_TAG),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EmojiLabel(
                stringResource(R.string.make_admin),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = Dimens.spaceLg),
            )
            EmojiLabel(
                stringResource(
                    R.string.profile_make_admin_description,
                    if (IdentityFormatter.isNostrIdentityFallback(targetName)) {
                        IdentityFormatter.short(targetName, prefix = 10, suffix = 8)
                    } else {
                        targetName
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Dimens.spaceLg),
            )
            if (groups.isEmpty() && state.loadState == ProfileGroupPickerLoadState.READY) {
                Text(
                    stringResource(R.string.profile_no_promotable_groups),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
                )
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg),
                ) {
                    Text(stringResource(R.string.close))
                }
            } else if (groups.isEmpty()) {
                ProfileGroupPickerPendingState(state.loadState, onRetry)
            } else {
                if (state.loadState != ProfileGroupPickerLoadState.READY) {
                    ProfileGroupPickerPendingState(state.loadState, onRetry)
                }
                FlowSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.forward_search_chats),
                    modifier = Modifier.padding(horizontal = Dimens.spaceLg),
                )
                WhiteNoiseLazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    if (filteredGroups.isEmpty()) {
                        item {
                            WhiteNoiseEmptyState(stringResource(R.string.no_matches))
                        }
                    }
                    items(filteredGroups, key = { (item, _) -> item.group.groupIdHex }) { (item, title) ->
                        val selected = item.group.groupIdHex == selectedGroupId
                        ChatPickerRow(
                            appState = appState,
                            item = item,
                            title = title,
                            selected = selected,
                            enabled = !busy,
                            onToggle = { selectedGroupId = it },
                        )
                    }
                }
                WhiteNoiseCompactButton(
                    onClick = { confirmGroupId = selectedGroup?.group?.groupIdHex },
                    enabled = selectedGroup != null && target.accountIdHex.isNotBlank() && !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                            strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                        )
                    } else {
                        Icon(Icons.Default.Shield, contentDescription = null)
                    }
                    Spacer(Modifier.width(Dimens.spaceSm))
                    Text(stringResource(R.string.make_admin))
                }
            }
        }
    }
    groups.firstOrNull { it.group.groupIdHex == confirmGroupId }?.let { group ->
        val avatar = rememberChatListGroupAvatar(appState, group)
        GroupMembersReviewDialog(
            appState = appState,
            groups =
                listOf(
                    MemberReviewGroup(
                        group.group.groupIdHex,
                        chatListItemDisplayTitle(group, appState, groupTitleCopy),
                        avatar.pictureUrl,
                        avatar.image,
                        groupAnimation = avatar.groupAnimation,
                    ),
                ),
            members = listOf(target),
            busy = busy,
            title = stringResource(R.string.make_admin),
            description = null,
            invitation = false,
            confirmLabel = stringResource(R.string.make_admin),
            onConfirm = {
                confirmGroupId = null
                onPromote(group)
            },
            onDismiss = { confirmGroupId = null },
        )
    }
}

/** Loading row, or a failure row with a retry button, shown while the group picker list is unavailable. */
@Composable
@Suppress("FunctionNaming")
private fun ProfileGroupPickerPendingState(
    loadState: ProfileGroupPickerLoadState,
    onRetry: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loadState == ProfileGroupPickerLoadState.LOADING) {
            CircularProgressIndicator(
                modifier = Modifier.size(WhiteNoiseSizes.ProgressRowLeading),
                strokeWidth = WhiteNoiseSizes.ProgressRowLeadingStroke,
            )
        }
        Text(
            stringResource(
                if (loadState == ProfileGroupPickerLoadState.FAILED) {
                    R.string.profile_addable_groups_failed
                } else {
                    R.string.profile_addable_groups_loading
                },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (loadState == ProfileGroupPickerLoadState.FAILED) {
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}
