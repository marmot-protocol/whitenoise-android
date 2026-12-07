package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val MEMBER_LIST_VIEW_BUTTON_TAG = "chat_info.member_view"
internal const val MEMBER_LIST_VIEW_MENU_TAG = "chat_info.member_view.menu"
internal const val MEMBER_LIST_VIEW_CHIPS_TAG = "chat_info.member_view.chips"
internal const val MEMBER_LIST_VIEW_CLEAR_TAG = "chat_info.member_view.clear"

internal fun memberListViewMenuItemTag(choice: Enum<*>): String = "chat_info.member_view.${choice.name}"

internal fun memberListViewChipTag(choice: Enum<*>): String = "chat_info.member_view.chip.${choice.name}"

/**
 * The Members page's sort and role filter for one group and account. It survives recreation, starts at the default
 * for another group or account, and resets when the full page closes so the next visit opens in the default order.
 */
@Composable
internal fun rememberGroupMemberListViewState(
    groupIdHex: String,
    accountRef: String?,
    membersExpanded: Boolean,
): MutableState<GroupMemberListView> {
    val state =
        rememberSaveable(groupIdHex, accountRef, stateSaver = GroupMemberListView.Saver) {
            mutableStateOf(GroupMemberListView.DEFAULT)
        }
    LaunchedEffect(state, membersExpanded) {
        if (!membersExpanded) state.value = GroupMemberListView.DEFAULT
    }
    return state
}

/**
 * The sorted roster and the part shown. Display names resolve once into a map, with the members that have a real
 * name rather than a key fallback, so ordering, filtering and ranking are pure reads; the profile revision rebuilds
 * it when names or local aliases land. The [view] applies only on the full page, and the five-row preview keeps the
 * default order.
 */
@Composable
internal fun rememberGroupMemberRosterLists(
    inputs: GroupDetailsMembersInputs,
    membersExpanded: Boolean,
    view: GroupMemberListView,
): GroupMemberRosterLists {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val query = GroupMemberQuery(inputs.queryState.value.trim(), inputs.resolution.hex)
    val presentedMembers = controller.presentedMembers
    LaunchedEffect(presentedMembers, controller.pendingInviteMemberRefs) {
        appState.requestProfiles(
            presentedMembers.map { it.memberIdHex } + controller.pendingInviteMemberRefs,
        )
    }
    val locale = LocalConfiguration.current.locales[0]
    val memberNames =
        remember(presentedMembers, appState.profileRevisionForCompose, locale) {
            val named = HashSet<String>()
            val shown =
                presentedMembers.associate { member ->
                    val hex = member.memberIdHex
                    val name = appState.contactDisplayNameCachedOrNull(hex)?.also { named += hex }
                    hex to (name ?: appState.contactDisplayNameCached(hex))
                }
            GroupMemberNames(shown, named, locale)
        }
    val roles =
        remember(controller, activeAccountIdHex) {
            GroupMemberRoles({ GroupProjector.isActiveAccountMember(it, activeAccountIdHex) }, controller::isAdmin)
        }
    // Derived, so a role change (an admin read of the group or a pending mutation) re-sorts and refilters the roster
    // without other keys.
    val displayedMembers by
        remember(presentedMembers, memberNames, roles) {
            derivedStateOf {
                groupMembersInDisplayOrder(presentedMembers, memberNames.shownByHex, roles.isSelf, roles.isAdmin)
            }
        }
    val pageView = if (membersExpanded) view else GroupMemberListView.DEFAULT
    val visibleMembers by
        remember(displayedMembers, memberNames, roles, pageView, query, membersExpanded) {
            derivedStateOf {
                when {
                    query.text.isNotEmpty() || !pageView.isDefault ->
                        arrangeGroupMembers(displayedMembers, memberNames, roles, pageView, query)
                    membersExpanded || displayedMembers.size <= GROUP_MEMBERS_PREVIEW_COUNT -> displayedMembers
                    else -> displayedMembers.take(GROUP_MEMBERS_PREVIEW_COUNT)
                }
            }
        }
    return GroupMemberRosterLists(displayedMembers, visibleMembers)
}

/** The filter entry beside member search: a plain icon that fills while a sort or role filter is active. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListViewButton(viewState: MutableState<GroupMemberListView>) {
    var view by viewState
    var menuOpen by remember { mutableStateOf(false) }
    val description =
        if (view.isDefault) {
            stringResource(R.string.member_list_sort_and_filter)
        } else {
            pluralStringResource(R.plurals.member_list_sort_and_filter_active, view.activeCount, view.activeCount)
        }
    val active = !view.isDefault
    Box {
        val modifier =
            Modifier.testTag(MEMBER_LIST_VIEW_BUTTON_TAG).semantics {
                contentDescription = description
                selected = active
            }
        // One button whose colors change, so focus stays on it when a choice changes the active state.
        IconButton(
            onClick = { menuOpen = true },
            modifier = modifier,
            colors = if (active) IconButtonDefaults.filledIconButtonColors() else IconButtonDefaults.iconButtonColors(),
        ) {
            Icon(painterResource(R.drawable.ic_filter_list), contentDescription = null)
        }
        WhiteNoiseDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            items = memberListViewMenuItems(view) { view = it },
            modifier = Modifier.testTag(MEMBER_LIST_VIEW_MENU_TAG),
        )
    }
}

@Composable
private fun memberListViewMenuItems(
    view: GroupMemberListView,
    onView: (GroupMemberListView) -> Unit,
): List<WhiteNoiseMenuItem> {
    val sortLabel = stringResource(R.string.member_list_sort_by)
    val roleLabel = stringResource(R.string.member_list_show)
    val sorts =
        GroupMemberSort.entries.mapIndexed { index, sort ->
            WhiteNoiseMenuItem(
                label = stringResource(sort.labelRes()),
                selected = view.sort == sort,
                onClick = { onView(view.copy(sort = sort)) },
                modifier = Modifier.testTag(memberListViewMenuItemTag(sort)),
                sectionLabel = sortLabel.takeIf { index == 0 },
                closesMenu = false,
            )
        }
    val roles =
        GroupMemberRoleFilter.entries.mapIndexed { index, role ->
            WhiteNoiseMenuItem(
                label = stringResource(role.labelRes()),
                selected = view.role == role,
                onClick = { onView(view.copy(role = role)) },
                modifier = Modifier.testTag(memberListViewMenuItemTag(role)),
                sectionLabel = roleLabel.takeIf { index == 0 },
                closesMenu = false,
            )
        }
    return sorts + roles
}

/**
 * The active sort and role as removable chips, with Clear all first so resetting stays one tap away even when the
 * choices empty the list. Shown on the full Members page only while the view differs from the default.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListViewChips(viewState: MutableState<GroupMemberListView>) {
    var view by viewState
    if (view.isDefault) return
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .padding(bottom = Dimens.spaceSm)
                .testTag(MEMBER_LIST_VIEW_CHIPS_TAG),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = { view = GroupMemberListView.DEFAULT },
            modifier = Modifier.testTag(MEMBER_LIST_VIEW_CLEAR_TAG),
        ) {
            Text(stringResource(R.string.chat_list_search_clear_all_filters))
        }
        if (view.sort != GroupMemberSort.Default) {
            MemberListViewChip(stringResource(view.sort.labelRes()), view.sort) {
                view = view.copy(sort = GroupMemberSort.Default)
            }
        }
        if (view.role != GroupMemberRoleFilter.All) {
            MemberListViewChip(stringResource(view.role.labelRes()), view.role) {
                view = view.copy(role = GroupMemberRoleFilter.All)
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun MemberListViewChip(
    label: String,
    choice: Enum<*>,
    onRemove: () -> Unit,
) {
    WhiteNoiseFilterChip(
        selected = true,
        onClick = onRemove,
        label = { Text(label) },
        trailingIcon = { Icon(painterResource(R.drawable.ic_close), contentDescription = null) },
        modifier = Modifier.testTag(memberListViewChipTag(choice)),
        showCheck = false,
        contentDescription = stringResource(R.string.chat_list_search_filter_remove, label),
    )
}

private fun GroupMemberSort.labelRes(): Int =
    when (this) {
        GroupMemberSort.Default -> R.string.member_list_sort_default
        GroupMemberSort.NameAscending -> R.string.member_list_sort_name_ascending
        GroupMemberSort.NameDescending -> R.string.member_list_sort_name_descending
    }

private fun GroupMemberRoleFilter.labelRes(): Int =
    when (this) {
        GroupMemberRoleFilter.All -> R.string.member_list_role_all
        GroupMemberRoleFilter.Admins -> R.string.member_list_role_admins
        GroupMemberRoleFilter.Members -> R.string.member_list_role_members
    }
