package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

// The members roster reads the details screen's state through this holder where it uses it. Mutable state stays a
// State handle so each read and write still happens where the value is used.

// Members shown in Group Details before the "See all" expander.
internal const val GROUP_MEMBERS_PREVIEW_COUNT = 5

/** What the members roster and the members page read from the details screen. */
@Stable
internal data class GroupDetailsMembersInputs(
    val sheets: GroupDetailsSheetInputs,
    val listState: LazyListState,
    val expandedState: MutableState<Boolean>,
    val autoOpenedState: MutableState<Boolean>,
    val searchOpenState: MutableState<Boolean>,
    val queryState: MutableState<String>,
    val searchRetryState: MutableIntState,
    val resolution: GroupMemberSearchResolution,
    val accountDevicesReadiness: AccountDevicesReadinessFfi?,
    val clipboard: ClipboardCopier,
    val groupFeedback: @Composable () -> Unit,
    val rosterLoadStatus: @Composable () -> Unit,
)

/** The roster pieces the overview's members section and the members page compose from the same state. */
@Stable
internal class GroupDetailsMemberSections(
    val roster: @Composable () -> GroupMemberRosterLists,
    val header: @Composable (List<AppGroupMemberRecordFfi>) -> Unit,
    val row: @Composable (Int, AppGroupMemberRecordFfi, Int, GroupMemberRosterSurface) -> Unit,
    val pendingInvite: @Composable (GroupPendingInvite) -> Unit,
    val content: @Composable () -> Unit,
    val inviteDeliveries: GroupInviteDeliveries?,
)

/** Builds the roster, header, row and section composables the details screen shares between its routes. */
@Suppress("FunctionNaming", "LongMethod", "ComposableNaming", "CyclomaticComplexMethod")
@Composable
internal fun groupDetailsMemberSections(inputs: GroupDetailsMembersInputs): GroupDetailsMemberSections {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val activeMutation by inputs.sheets.activeMutationState
    val rosterReady = inputs.sheets.addMember.rosterReady
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val clipboard = inputs.clipboard
    val accountDevicesReadiness = inputs.accountDevicesReadiness
    var membersExpanded by inputs.expandedState
    var membersAutoOpened by inputs.autoOpenedState
    val memberQuery by inputs.queryState
    val detailsMorph = inputs.sheets.detailsMorph
    val rosterLoadStatus = inputs.rosterLoadStatus
    // #612 order with the Members page's sort, role filter and ranked search (GroupMemberListControls.kt).
    val memberViewState =
        rememberGroupMemberListViewState(controller.group.groupIdHex, appState.activeAccountRef, membersExpanded)
    val memberRoster: @Composable () -> GroupMemberRosterLists = {
        rememberGroupMemberRosterLists(inputs, membersExpanded, memberViewState.value)
    }
    val memberHeader: @Composable (List<AppGroupMemberRecordFfi>) -> Unit = { visibleMembers ->
        GroupMemberListHeader(inputs, memberViewState, membersExpanded, visibleMembers)
    }
    val inviteDeliveries = if (isDm) null else rememberGroupInviteDeliveries(appState, controller)
    val accountDeviceBlockers = rememberGroupAccountDeviceBlockers(accountDevicesReadiness, controller.isSelfAdmin)
    val memberRow: @Composable (Int, AppGroupMemberRecordFfi, Int, GroupMemberRosterSurface) -> Unit =
        { index, member, count, roster ->
            GroupMemberRosterRow(
                appState = appState,
                controller = controller,
                member = member,
                index = index,
                count = count,
                isSelfRow = GroupProjector.isActiveAccountMember(member, activeAccountIdHex),
                mutationPending =
                    controller.isMemberMutationPending(member.memberIdHex) ||
                        activeMutation?.target == member.memberIdHex,
                nativeGroup = roster.token,
                suppressChrome = roster.suppressChrome,
                inviteDeliveries = inviteDeliveries,
                accountDeviceBlock = accountDeviceBlockers[member.memberIdHex.lowercase()],
            )
        }
    val pendingInviteRow: @Composable (GroupPendingInvite) -> Unit = { invite ->
        GroupPendingInviteRow(appState, invite) { clipboard.copy(it) }
    }
    val memberContent: @Composable () -> Unit = {
        if (!isDm) {
            // Keep the member header, identities, pending invitations and the
            // full-roster action in one contiguous primary section. PersonRow
            // already provides Material touch heights and internal padding.
            Column(Modifier.testTag("chat_info.members")) {
                if (!rosterReady) {
                    rosterLoadStatus()
                } else {
                    val (displayedMembers, visibleMembers) = memberRoster()
                    memberHeader(visibleMembers)
                    val memberNeedle = memberQuery.trim()
                    val roster = rememberGroupMemberRosterSurface(detailsMorph, membersExpanded)
                    Column(Modifier.fillMaxWidth().then(roster.modifier)) {
                        GroupMemberIdentityRows(visibleMembers) { index, member ->
                            memberRow(index, member, visibleMembers.size, roster)
                        }
                    }
                    val canExpandMembers =
                        memberNeedle.isEmpty() &&
                            !membersExpanded &&
                            displayedMembers.size > GROUP_MEMBERS_PREVIEW_COUNT
                    if (canExpandMembers) {
                        SettingsGroup(
                            modifier =
                                Modifier
                                    .padding(top = WhiteNoiseSpacing.Related)
                                    .testTag("chat_info.all_members"),
                        ) {
                            row("all_members") { rowContext ->
                                SettingsLink(
                                    context = rowContext,
                                    title = stringResource(R.string.see_all_members),
                                    routeKey = "members",
                                    onClick = {
                                        membersAutoOpened = false
                                        membersExpanded = true
                                    },
                                    leading = {
                                        SettingsLeadingIcon(R.drawable.ic_group)
                                    },
                                )
                            }
                        }
                    }
                    groupPendingInvites(controller, inviteDeliveries).forEach { pendingInviteRow(it) }
                }
            }
        }
    }
    return GroupDetailsMemberSections(
        roster = memberRoster,
        header = memberHeader,
        row = memberRow,
        pendingInvite = pendingInviteRow,
        content = memberContent,
        inviteDeliveries = inviteDeliveries,
    )
}

/** The members page: the full roster as a lazy list under its own route. */
@Suppress("FunctionNaming", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsMembersPage(
    inputs: GroupDetailsMembersInputs,
    sections: GroupDetailsMemberSections,
) {
    val controller = inputs.sheets.controller
    val onBack = inputs.sheets.onBack
    val rosterReady = inputs.sheets.addMember.rosterReady
    val membersListState = inputs.listState
    var membersExpanded by inputs.expandedState
    val membersAutoOpened by inputs.autoOpenedState
    val memberSearchOpen by inputs.searchOpenState
    val detailsMorph = inputs.sheets.detailsMorph
    val groupFeedback = inputs.groupFeedback
    val rosterLoadStatus = inputs.rosterLoadStatus
    val memberRoster = sections.roster
    val memberHeader = sections.header
    val memberRow = sections.row
    val pendingInviteRow = sections.pendingInvite
    val inviteDeliveries = sections.inviteDeliveries
    val closeMembers = { if (membersAutoOpened) onBack() else membersExpanded = false }
    BackHandler(onBack = closeMembers)
    inputs.sheets.detailsRoute {
        // Lazy: opening a large group composes only the member rows on screen.
        val lists = if (rosterReady) memberRoster() else null
        val memberCount = lists?.visible?.size ?: 0
        val roster = rememberMembersPageRoster(detailsMorph, membersExpanded, membersListState, memberCount)
        GroupMembersScreen(
            onBack = closeMembers,
            listState = membersListState,
            feedback = groupFeedback,
            roster = roster,
        ) {
            if (lists == null) {
                item(key = "roster-status") { rosterLoadStatus() }
            } else {
                val visibleMembers = lists.visible
                val keys = groupMemberRowKeys(visibleMembers)
                item(key = "roster-header") { PinnedWhile(memberSearchOpen) { memberHeader(visibleMembers) } }
                items(
                    count = visibleMembers.size,
                    key = { keys[it] },
                    contentType = { GROUP_MEMBER_ROW_CONTENT_TYPE },
                ) { index ->
                    memberRow(index, visibleMembers[index], visibleMembers.size, roster)
                }
                items(groupPendingInvites(controller, inviteDeliveries)) { pendingInviteRow(it) }
            }
        }
    }
}
