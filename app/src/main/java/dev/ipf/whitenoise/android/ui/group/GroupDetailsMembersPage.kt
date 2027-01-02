package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ExpiredInvitePlacement
import dev.ipf.whitenoise.android.state.ExpiredInviteRow
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.GroupInviteNotices
import dev.ipf.whitenoise.android.state.cancelPendingInvite
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.common.ProvideLookalikeRows
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.rememberSurfaceContainerLowBackdrop
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import java.text.NumberFormat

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
    val clipboard: ClipboardCopier,
    val groupFeedback: @Composable () -> Unit,
    val rosterLoadStatus: @Composable () -> Unit,
)

/** The roster pieces the overview's members hub row and the full members page compose from the same state. */
@Stable
internal class GroupDetailsMemberSections(
    val roster: @Composable () -> GroupMemberRosterLists,
    val header: @Composable (List<AppGroupMemberRecordFfi>) -> Unit,
    val row: @Composable (Int, AppGroupMemberRecordFfi, Int, GroupMemberRosterSurface) -> Unit,
    val pendingInvite: @Composable (GroupPendingInvite) -> Unit,
    val openMembers: () -> Unit,
    val rosterLoadError: @Composable () -> Unit,
    val invites: GroupInviteTracking,
    val selection: GroupMemberSelection,
    val expiredInvites: @Composable () -> ExpiredInvitePlacement = { ExpiredInvitePlacement.EMPTY },
    val expiredInvite: @Composable (ExpiredInviteRow) -> Unit = {},
) {
    /** Per-person Welcome deliveries, shared by the roster rows and pending rows. */
    val inviteDeliveries: GroupInviteDeliveries? get() = invites.deliveries
}

/** Builds the roster, header, row and section composables the details screen shares between its routes. */
@Suppress("FunctionNaming", "LongMethod", "ComposableNaming", "CyclomaticComplexMethod")
@Composable
internal fun groupDetailsMemberSections(inputs: GroupDetailsMembersInputs): GroupDetailsMemberSections {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val rosterReady = inputs.sheets.addMember.rosterReady
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val clipboard = inputs.clipboard
    var membersExpanded by inputs.expandedState
    var membersAutoOpened by inputs.autoOpenedState
    val rosterLoadStatus = inputs.rosterLoadStatus
    val deviceStatus = rememberGroupMemberDeviceStatus(controller, isDm)
    val selection = rememberGroupMemberSelection(controller, activeAccountIdHex, membersExpanded)
    // #612 order with the Members page's sort, filters and ranked search (GroupMemberListControls.kt).
    val memberViewState =
        rememberGroupMemberListViewState(controller, membersExpanded, deviceStatus.canSeePeerStatus)
    val memberRoster: @Composable () -> GroupMemberRosterLists = {
        rememberGroupMemberRosterLists(inputs, membersExpanded, memberViewState.value, deviceStatus)
    }
    val memberHeader: @Composable (List<AppGroupMemberRecordFfi>) -> Unit = { visibleMembers ->
        GroupMemberListHeader(inputs, memberViewState, membersExpanded, visibleMembers, deviceStatus, selection)
    }
    val invites = rememberGroupInviteTracking(appState, controller, isDm)
    val inviteNotices = if (isDm) null else rememberGroupInviteNotices(appState, controller)
    // Screen-level scope: scrolling a row out of the lazy list never cancels its dismissal.
    val dismissExpired = rememberExpiredInviteDismisser(inviteNotices)
    val memberRow = memberRowSection(inputs, invites.deliveries, inviteNotices, deviceStatus, dismissExpired, selection)
    val pendingInviteRow: @Composable (GroupPendingInvite) -> Unit = { invite ->
        GroupPendingInviteRow(
            appState = appState,
            invite = invite,
            controller = controller,
            onCopy = { clipboard.copy(it) },
            onCancel = { ref ->
                if (controller.cancelPendingInvite(ref)) {
                    inputs.sheets.addMember.draft.selection
                        .removeAll { it.accountIdHex.equals(ref, ignoreCase = true) }
                    inputs.sheets.addMember.draft.adminSelection
                        .removeAll { it.equals(ref, ignoreCase = true) }
                }
            },
        )
    }
    val openMembers = {
        membersAutoOpened = false
        membersExpanded = true
    }
    val rosterLoadError = memberRosterLoadError(controller, isDm, rosterLoadStatus)
    return GroupDetailsMemberSections(
        roster = memberRoster,
        header = memberHeader,
        row = memberRow,
        pendingInvite = pendingInviteRow,
        openMembers = openMembers,
        rosterLoadError = rosterLoadError,
        invites = invites,
        selection = selection,
        expiredInvites = {
            rememberExpiredInvitePlacement(
                rosterReady,
                controller,
                invites.deliveries,
                inviteNotices,
                activeAccountIdHex,
            )
        },
        expiredInvite = { GroupExpiredInviteRow(appState, controller, it, inviteNotices, dismissExpired) },
    )
}

/**
 * One member card with this account's invitation status for them and, when it expired, its Dismiss action. The card
 * follows [selection].
 */
@Composable
private fun memberRowSection(
    inputs: GroupDetailsMembersInputs,
    inviteDeliveries: GroupInviteDeliveries?,
    inviteNotices: GroupInviteNotices?,
    deviceStatus: GroupMemberDeviceStatus,
    onDismissExpired: (String) -> Unit,
    selection: GroupMemberSelection,
): @Composable (Int, AppGroupMemberRecordFfi, Int, GroupMemberRosterSurface) -> Unit {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val activeAccountIdHex = inputs.sheets.addMember.activeAccountIdHex
    val clipboard = inputs.clipboard
    return { index, member, count, roster ->
        val activeMutation by inputs.sheets.activeMutationState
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
            accountDeviceBlock = deviceStatus.blockerFor(member.memberIdHex),
            onCopy = { clipboard.copy(it) },
            inviteNotices = inviteNotices,
            onDismissExpired = onDismissExpired,
            selection = selection.row(member.memberIdHex),
        )
    }
}

/** Shows the roster load failure callout for groups whose authoritative member list failed or diverged. */
private fun memberRosterLoadError(
    controller: dev.ipf.whitenoise.android.state.ConversationController,
    isDm: Boolean,
    rosterLoadStatus: @Composable () -> Unit,
): @Composable () -> Unit =
    {
        val state = controller.memberRosterState
        if (!isDm &&
            (
                state == dev.ipf.whitenoise.android.state.GroupRosterLoadState.FAILED ||
                    state == dev.ipf.whitenoise.android.state.GroupRosterLoadState.INCONSISTENT
            )
        ) {
            rosterLoadStatus()
        }
    }

/** Single 1-line hub row for Group Details linking to the full searchable, filterable Members page. */
internal fun SettingsGroupScope.groupMembersHubRow(
    rosterState: dev.ipf.whitenoise.android.state.GroupRosterLoadState,
    memberCount: Int,
    pendingCount: Int,
    onOpen: () -> Unit,
) {
    row("members") { rowContext ->
        val showCount = memberCount > 0
        val countLabel = pluralStringResource(R.plurals.group_member_count, memberCount, memberCount)
        val isInitialLoad =
            !showCount && rosterState == dev.ipf.whitenoise.android.state.GroupRosterLoadState.LOADING
        val pendingSubtitle =
            if (showCount && pendingCount > 0) {
                stringResource(R.string.group_members_pending_summary, countLabel, pendingCount)
            } else {
                null
            }
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.members),
            subtitle = pendingSubtitle,
            busy = isInitialLoad,
            routeKey = "members",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.all_members"),
            leading = { SettingsLeadingIcon(R.drawable.ic_group) },
            trailing =
                if (showCount && pendingSubtitle == null) {
                    {
                        val locale = LocalConfiguration.current.locales[0]
                        val localizedCount = NumberFormat.getIntegerInstance(locale).format(memberCount)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = localizedCount,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.semantics { contentDescription = countLabel },
                            )
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = null,
                            )
                        }
                    }
                } else {
                    null
                },
        )
    }
}

/** The members page: the full roster as a lazy list under its own route, where an admin can also select people. */
@Suppress("FunctionNaming", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsMembersPage(
    inputs: GroupDetailsMembersInputs,
    sections: GroupDetailsMemberSections,
    actions: GroupDetailsActions,
) {
    val controller = inputs.sheets.controller
    val onBack = inputs.sheets.onBack
    val rosterReady = inputs.sheets.addMember.rosterReady
    val listState = inputs.listState
    var membersExpanded by inputs.expandedState
    val membersAutoOpened by inputs.autoOpenedState
    val detailsMorph = inputs.sheets.detailsMorph
    val selection = sections.selection
    val closeMembers = { if (membersAutoOpened) onBack() else membersExpanded = false }
    BackHandler(onBack = closeMembers)
    // Registered last, so Back ends selection before it leaves the page.
    BackHandler(enabled = selection.selecting, onBack = selection.ticks::close)
    inputs.sheets.detailsRoute {
        // Lazy: opening a large group composes only the member rows on screen.
        val lists = if (rosterReady) sections.roster() else null
        val memberCount = lists?.visible?.size ?: 0
        val appState = inputs.sheets.appState
        val visibleMembers = lists?.visible
        val memberKeys = remember(visibleMembers) { visibleMembers?.let(::groupMemberRowKeys).orEmpty() }
        val pending = rememberGroupPendingInvites(lists?.withInvites == true, controller, sections.inviteDeliveries)
        if (rosterReady) RosterProfileEffect(controller, controller.presentedMembers, pending)
        val (localInvites, waitingInvites) = remember(pending) { pending.partition { !it.queued } }
        val localInviteCount = localInvites.size
        val roster = rememberMembersPageRoster(detailsMorph, membersExpanded, listState, memberCount, localInviteCount)
        val expiredInvites = if (lists?.withInvites == true) sections.expiredInvites().belowRoster else emptyList()
        ProvideLookalikeRows(appState, controller.boundAccountRef ?: appState.activeAccountRef) {
            GroupMembersScreen(
                onBack = closeMembers,
                listState = listState,
                feedback = inputs.groupFeedback,
                roster = roster,
                selecting = groupMemberSelectionChrome(inputs, selection, lists?.displayed.orEmpty()),
            ) {
                if (visibleMembers == null) {
                    item(key = "roster-status") { inputs.rosterLoadStatus() }
                } else {
                    // Recent local admissions stay visible above long rosters and existing native invite plans.
                    items(items = localInvites.asReversed(), key = { "${it.queued}:${it.memberRef}" }) {
                        sections.pendingInvite(it)
                    }
                    item(key = "roster-header") { MembersPageHeader(inputs, sections, visibleMembers) }
                    items(
                        count = visibleMembers.size,
                        key = { memberKeys[it] },
                        contentType = { GROUP_MEMBER_ROW_CONTENT_TYPE },
                    ) { index ->
                        sections.row(index, visibleMembers[index], visibleMembers.size, roster)
                    }
                    items(waitingInvites, key = { "${it.queued}:${it.memberRef}" }) { sections.pendingInvite(it) }
                    items(items = expiredInvites, key = { "expired:${it.key}" }) { sections.expiredInvite(it) }
                }
            }
            GroupMemberRemovalReview(inputs, selection, actions)
        }
    }
}

/** The heading, search and filters, then the durable invite plans. They share one item, so rows keep their index. */
@Composable
private fun MembersPageHeader(
    inputs: GroupDetailsMembersInputs,
    sections: GroupDetailsMemberSections,
    visibleMembers: List<AppGroupMemberRecordFfi>,
) {
    val memberSearchOpen by inputs.searchOpenState
    Column {
        PinnedWhile(memberSearchOpen) { sections.header(visibleMembers) }
        if (!memberSearchOpen) {
            // Inside the header item, so the first member row keeps its lazy index.
            GroupInvitePlanCards(sections.invites.plans) { inputs.clipboard.copy(it) }
        }
    }
}

/** Memoizes the people [controller]'s group still waits on while [shown], for every surface that lists them. */
@Composable
internal fun rememberGroupPendingInvites(
    shown: Boolean,
    controller: dev.ipf.whitenoise.android.state.ConversationController,
    inviteDeliveries: GroupInviteDeliveries?,
): List<GroupPendingInvite> =
    remember(
        shown,
        controller.members,
        controller.pendingInviteMemberRefs,
        inviteDeliveries,
        inviteDeliveries?.deliveries,
        inviteDeliveries?.rosterAtRead,
    ) {
        if (shown) groupPendingInvites(controller, inviteDeliveries) else emptyList()
    }

/**
 * Full roster destination: the Members title over a plain back arrow, with no top-bar actions and no
 * add-members affordance — adding members belongs to the group info screen alone. The caller retains
 * its native renderer and controller-owned mutations. While the admin is [selecting] people, the title is
 * their count, Close replaces Back and the actions sit in a pinned bar, as in the chat list. The roster is
 * lazy, so opening a large group composes only the rows on screen; [roster] measures the list as its
 * viewport and outline.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMembersScreen(
    onBack: () -> Unit,
    listState: LazyListState,
    roster: GroupMemberRosterSurface,
    feedback: @Composable () -> Unit = {},
    selecting: GroupMemberSelectionChrome? = null,
    content: LazyListScope.() -> Unit,
) {
    SettingsScaffold(
        title = stringResource(R.string.members),
        onBack = selecting?.onClose ?: onBack,
        navigation = if (selecting == null) WhiteNoiseTopBarNavigation.Back else WhiteNoiseTopBarNavigation.Close,
        titleContent = selecting?.let { { GroupMemberSelectionTitle(it.count) } },
        bottomBar = { selecting?.let { GroupMemberSelectionBar(enabled = it.canRemove, onRemove = it.onRemove) } },
    ) {
        Column(Modifier.fillMaxSize().testTag("chat_info.members_screen")) {
            feedback()
            CompositionLocalProvider(LocalSettingsNativeViewport provides roster.viewport) {
                WhiteNoiseLazyColumn(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(roster.modifier)
                            .trackWhiteNoiseHeader(listState)
                            .testTag("chat_info.members_list"),
                    state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp),
                    backdrop = rememberSurfaceContainerLowBackdrop(),
                    content = content,
                )
            }
        }
    }
}
