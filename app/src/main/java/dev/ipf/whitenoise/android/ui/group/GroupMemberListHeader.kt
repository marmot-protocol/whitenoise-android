package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.newchat.FlowSearchField
import dev.ipf.whitenoise.android.ui.common.LocalSearchCollapse
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.rememberSearchCollapse
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.searchCollapseHost
import dev.ipf.whitenoise.android.ui.common.searchExpandReveal
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * The members heading with its search toggle and field, then the search status. On the full Members page
 * ([membersExpanded]) the heading also carries the sort and filter menu, and the active choices show as removable
 * chips under the field. An empty result from a query or a filter says so; the chips keep the reset beside it.
 * There an admin also gets Select, until [selection] is open.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListHeader(
    inputs: GroupDetailsMembersInputs,
    viewState: MutableState<GroupMemberListView>,
    membersExpanded: Boolean,
    visibleMembers: List<AppGroupMemberRecordFfi>,
    deviceStatus: GroupMemberDeviceStatus,
    selection: GroupMemberSelection,
) {
    var memberSearchOpen by inputs.searchOpenState
    var memberQuery by inputs.queryState
    GroupMemberHeadingRow {
        if (membersExpanded) {
            GroupMemberSelectButton(selection)
            GroupMemberListViewButton(viewState, deviceStatus)
        }
        IconButton(
            onClick = {
                memberSearchOpen = !memberSearchOpen
                if (!memberSearchOpen) memberQuery = ""
            },
            modifier = Modifier.padding(end = Dimens.spaceSm),
        ) {
            Icon(
                painterResource(
                    if (memberSearchOpen) R.drawable.ic_close else R.drawable.ic_search,
                ),
                contentDescription = stringResource(R.string.search_members),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    GroupMemberSearchFieldSlot(inputs)
    if (membersExpanded) GroupMemberListViewChips(viewState)
    // A sort never empties the list; only a filter can.
    val view = if (membersExpanded) viewState.value else GroupMemberListView.DEFAULT
    val deviceFiltered = view.devices != GroupMemberDeviceFilter.AnyStatus
    if (deviceFiltered && !deviceStatus.hasAnswer) {
        GroupMemberEmptyResult(R.string.group_member_device_filter_unavailable)
    } else {
        GroupMemberSearchStatus(inputs, deviceFiltered || view.role != GroupMemberRoleFilter.All, visibleMembers)
    }
}

/**
 * The Members heading beside its [controls]. On a narrow screen with large text the heading's longest word may not fit
 * next to them. The controls then take a line of their own, because a heading must never break inside a word.
 */
@Suppress("FunctionNaming")
@Composable
private fun GroupMemberHeadingRow(controls: @Composable RowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        horizontalArrangement = Arrangement.End,
        verticalArrangement = Arrangement.Center,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { SettingsSection(stringResource(R.string.members), endInset = 0.dp) }
        Row(verticalAlignment = Alignment.CenterVertically, content = controls)
    }
}

/** Move the roster with the search reveal. Clip the closing picture to the space still above the first row. */
@Suppress("FunctionNaming")
@Composable
private fun GroupMemberSearchFieldSlot(inputs: GroupDetailsMembersInputs) {
    val memberSearchOpen by inputs.searchOpenState
    var memberQuery by inputs.queryState
    val memberSearchCollapse = rememberSearchCollapse(memberSearchOpen)
    val slot = Modifier.fillMaxWidth().clipToBounds().searchCollapseHost(memberSearchCollapse)
    val motion = if (memberSearchOpen) SurfaceMotion.Open else SurfaceMotion.Close
    Box(if (rememberSystemAnimationsEnabled()) slot.animateContentSize(motion.spec()) else slot) {
        if (memberSearchOpen) {
            CompositionLocalProvider(LocalSearchCollapse provides memberSearchCollapse) {
                FlowSearchField(
                    value = memberQuery,
                    onValueChange = { memberQuery = it },
                    placeholder = stringResource(R.string.search_members),
                    clipboardInput = GroupMemberIdentitySearch::clipboardInput,
                    modifier =
                        Modifier
                            .testTag("chat_info.member_search")
                            .padding(horizontal = Dimens.spaceLg)
                            .padding(bottom = Dimens.spaceSm)
                            .searchExpandReveal(memberQuery),
                )
            }
        }
    }
}

/** Identity resolution progress, or an empty result from the query or the filter with Retry when it can help. */
@Suppress("FunctionNaming")
@Composable
private fun GroupMemberSearchStatus(
    inputs: GroupDetailsMembersInputs,
    filtered: Boolean,
    visibleMembers: List<AppGroupMemberRecordFfi>,
) {
    val memberQuery by inputs.queryState
    var memberSearchRetry by inputs.searchRetryState
    val memberResolution = inputs.resolution
    val memberNeedle = memberQuery.trim()
    if (memberResolution.resolving) {
        val resolvingDescription = stringResource(R.string.recipient_preview_resolving)
        CircularProgressIndicator(
            Modifier
                .padding(horizontal = Dimens.spaceLg)
                .semantics {
                    contentDescription = resolvingDescription
                    liveRegion = LiveRegionMode.Polite
                },
        )
    } else if ((memberNeedle.isNotEmpty() || filtered) && visibleMembers.isEmpty()) {
        GroupMemberEmptyResult(R.string.no_matches)
        if (memberResolution.canRetry) {
            TextButton(onClick = { memberSearchRetry++ }) { Text(stringResource(R.string.retry)) }
        }
    }
}

/** Why the roster below lists nobody, announced politely when it changes. */
@Suppress("FunctionNaming")
@Composable
private fun GroupMemberEmptyResult(
    @StringRes messageRes: Int,
) {
    Text(
        stringResource(messageRes),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            Modifier
                .padding(horizontal = Dimens.spaceLg)
                .testTag("chat_info.member_no_matches")
                .semantics { liveRegion = LiveRegionMode.Polite },
    )
}
