package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.requestRosterProfiles
import dev.ipf.whitenoise.android.ui.common.ActiveFilterChip
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseActiveFilterRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterIconButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.theme.Dimens

internal const val MEMBER_LIST_VIEW_BUTTON_TAG = "chat_info.member_view"
internal const val MEMBER_LIST_VIEW_MENU_TAG = "chat_info.member_view.menu"
internal const val MEMBER_LIST_VIEW_CHIPS_TAG = "chat_info.member_view.chips"
internal const val MEMBER_LIST_VIEW_CLEAR_TAG = "chat_info.member_view.clear"
internal const val MEMBER_LIST_VIEW_MENU_CLEAR_TAG = "chat_info.member_view.menu.clear"

internal fun memberListViewMenuItemTag(choice: Enum<*>): String = "chat_info.member_view.${choice.name}"

internal fun memberListViewChipTag(choice: Enum<*>): String = "chat_info.member_view.chip.${choice.name}"

/**
 * The Members page's sort and role filter for one group and account. It survives recreation, starts at the default
 * for another group or account, and resets when the full page closes so the next visit opens in the default order.
 * The linked-device choice also resets once the page stops offering it: the viewer may no longer see other members'
 * status, or the group already has linked devices or can never have them. The returned state leaves that choice out at
 * once, in the same composition.
 */
@Composable
internal fun rememberGroupMemberListViewState(
    controller: ConversationController,
    membersExpanded: Boolean,
    canSeePeerStatus: Boolean,
): MutableState<GroupMemberListView> {
    val accountRef = controller.appState.activeAccountRef
    val state =
        rememberSaveable(controller.group.groupIdHex, accountRef, stateSaver = GroupMemberListView.Saver) {
            mutableStateOf(GroupMemberListView.DEFAULT)
        }
    LaunchedEffect(state, membersExpanded) {
        if (!membersExpanded) state.value = GroupMemberListView.DEFAULT
    }
    LaunchedEffect(state, canSeePeerStatus) {
        if (!canSeePeerStatus) state.value = state.value.copy(devices = GroupMemberDeviceFilter.AnyStatus)
    }
    return if (canSeePeerStatus) state else remember(state) { AnyDeviceStatusViewState(state) }
}

/**
 * [saved] read without its linked-device choice, so the first composition that stops offering the choice no longer
 * applies it, before the effect has cleared the saved value.
 */
private class AnyDeviceStatusViewState(
    private val saved: MutableState<GroupMemberListView>,
) : MutableState<GroupMemberListView> {
    override var value: GroupMemberListView
        get() = saved.value.copy(devices = GroupMemberDeviceFilter.AnyStatus)
        set(view) {
            saved.value = view
        }

    /** Reads the same view as [value]. */
    override fun component1(): GroupMemberListView = value

    /** Writes through [value]. */
    override fun component2(): (GroupMemberListView) -> Unit = { value = it }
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
    deviceStatus: GroupMemberDeviceStatus,
): GroupMemberRosterLists {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val query = GroupMemberQuery(inputs.queryState.value.trim(), inputs.resolution.hex)
    val presentedMembers = controller.presentedMembers
    val account = controller.conversationAccountRef
    LaunchedEffect(account, presentedMembers, controller.pendingInviteMemberRefs) {
        appState.requestRosterProfiles(
            account,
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
        remember(displayedMembers, memberNames, roles, pageView, query, membersExpanded, deviceStatus) {
            derivedStateOf {
                when {
                    query.text.isNotEmpty() || !pageView.isDefault ->
                        arrangeGroupMembers(displayedMembers, memberNames, roles, pageView, query, deviceStatus)
                    membersExpanded || displayedMembers.size <= GROUP_MEMBERS_PREVIEW_COUNT -> displayedMembers
                    else -> displayedMembers.take(GROUP_MEMBERS_PREVIEW_COUNT)
                }
            }
        }
    // Nobody invited has a readiness answer yet, so a specific linked-device choice leaves invitations out too.
    val withInvites = pageView.devices == GroupMemberDeviceFilter.AnyStatus
    return GroupMemberRosterLists(displayedMembers, visibleMembers, withInvites)
}

/** The filter entry beside member search: a plain icon that fills while a sort or filter is active. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListViewButton(
    viewState: MutableState<GroupMemberListView>,
    deviceStatus: GroupMemberDeviceStatus,
) {
    var view by viewState
    var menuOpen by remember { mutableStateOf(false) }
    val description =
        if (view.isDefault) {
            stringResource(R.string.member_list_sort_and_filter)
        } else {
            pluralStringResource(R.plurals.member_list_sort_and_filter_active, view.activeCount, view.activeCount)
        }
    Box {
        WhiteNoiseFilterIconButton(
            active = !view.isDefault,
            description = description,
            onClick = { menuOpen = true },
            modifier = Modifier.testTag(MEMBER_LIST_VIEW_BUTTON_TAG),
        )
        WhiteNoiseDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            items = memberListViewMenuItems(view, deviceStatus) { view = it },
            modifier = Modifier.testTag(MEMBER_LIST_VIEW_MENU_TAG),
        )
    }
}

/** The sort, role and, where the page offers them, linked-device choices, then Clear all while any is active. */
@Composable
private fun memberListViewMenuItems(
    view: GroupMemberListView,
    deviceStatus: GroupMemberDeviceStatus,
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
    val devices =
        if (deviceStatus.canSeePeerStatus) {
            memberDeviceMenuItems(view.devices, deviceStatus.hasAnswer) { onView(view.copy(devices = it)) }
        } else {
            emptyList()
        }
    // Clear all joins once a choice is active, as in the chat search filter menu.
    val clearAll =
        if (view.isDefault) {
            emptyList()
        } else {
            listOf(
                WhiteNoiseMenuItem(
                    label = stringResource(R.string.chat_list_search_clear_all_filters),
                    onClick = { onView(GroupMemberListView.DEFAULT) },
                    modifier = Modifier.testTag(MEMBER_LIST_VIEW_MENU_CLEAR_TAG),
                ),
            )
        }
    return sorts + roles + devices + clearAll
}

/** The linked-device choices. Without an answer the section says so and only the neutral choice stays open. */
@Composable
private fun memberDeviceMenuItems(
    selected: GroupMemberDeviceFilter,
    hasAnswer: Boolean,
    onSelect: (GroupMemberDeviceFilter) -> Unit,
): List<WhiteNoiseMenuItem> {
    val section =
        stringResource(
            if (hasAnswer) R.string.group_account_devices_title else R.string.group_member_device_filter_unavailable,
        )
    return GroupMemberDeviceFilter.entries.mapIndexed { index, choice ->
        WhiteNoiseMenuItem(
            label = stringResource(choice.labelRes()),
            selected = selected == choice,
            enabled = hasAnswer || choice == GroupMemberDeviceFilter.AnyStatus,
            onClick = { onSelect(choice) },
            modifier = Modifier.testTag(memberListViewMenuItemTag(choice)),
            sectionLabel = section.takeIf { index == 0 },
            closesMenu = false,
        )
    }
}

/**
 * The active sort and filters as removable chips, with Clear all first so resetting stays one tap away even when the
 * choices empty the list. Shown on the full Members page only while the view differs from the default.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListViewChips(viewState: MutableState<GroupMemberListView>) {
    var view by viewState
    if (view.isDefault) return
    val chips =
        listOfNotNull(
            memberListViewChip(view.sort.takeIf { it != GroupMemberSort.Default }, view.sort.labelRes()) {
                view = view.copy(sort = GroupMemberSort.Default)
            },
            memberListViewChip(view.role.takeIf { it != GroupMemberRoleFilter.All }, view.role.labelRes()) {
                view = view.copy(role = GroupMemberRoleFilter.All)
            },
            memberListViewChip(
                view.devices.takeIf { it != GroupMemberDeviceFilter.AnyStatus },
                view.devices.labelRes(),
            ) {
                view = view.copy(devices = GroupMemberDeviceFilter.AnyStatus)
            },
        )
    WhiteNoiseActiveFilterRow(
        chips = chips,
        onClearAll = { view = GroupMemberListView.DEFAULT },
        clearAllTestTag = MEMBER_LIST_VIEW_CLEAR_TAG,
        modifier = Modifier.padding(bottom = Dimens.spaceSm).testTag(MEMBER_LIST_VIEW_CHIPS_TAG),
    )
}

/** A removable chip for [choice], or null when that part of the view is at its default. */
@Composable
private fun memberListViewChip(
    choice: Enum<*>?,
    labelRes: Int,
    onRemove: () -> Unit,
): ActiveFilterChip? {
    val label = stringResource(labelRes)
    val removeDescription = stringResource(R.string.chat_list_search_filter_remove, label)
    return choice?.let {
        ActiveFilterChip(
            key = it.name,
            removeDescription = removeDescription,
            testTag = memberListViewChipTag(it),
            onRemove = onRemove,
            label = { Text(label) },
        )
    }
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
