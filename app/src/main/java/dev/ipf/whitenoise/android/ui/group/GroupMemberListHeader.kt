package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalDensity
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
import dev.ipf.whitenoise.android.ui.common.rememberSearchCollapse
import dev.ipf.whitenoise.android.ui.common.searchCollapseHost
import dev.ipf.whitenoise.android.ui.common.searchExpandReveal
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * The members heading with its search toggle and field, then the search status. On the full Members page
 * ([membersExpanded]) the heading also carries the sort and filter menu, and the active choices show as removable
 * chips under the field. An empty result from a query or a filter says so; the chips keep the reset beside it.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMemberListHeader(
    inputs: GroupDetailsMembersInputs,
    viewState: MutableState<GroupMemberListView>,
    membersExpanded: Boolean,
    visibleMembers: List<AppGroupMemberRecordFfi>,
) {
    var memberSearchOpen by inputs.searchOpenState
    var memberQuery by inputs.queryState
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            SettingsSection(stringResource(R.string.members))
        }
        if (membersExpanded) GroupMemberListViewButton(viewState)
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
    // A sort never empties the list; only a role filter can.
    val roleFiltered = membersExpanded && viewState.value.role != GroupMemberRoleFilter.All
    GroupMemberSearchStatus(inputs, roleFiltered, visibleMembers)
}

/** The search field under the heading; the slot keeps its height while the closed field shrinks into the icon. */
@Suppress("FunctionNaming")
@Composable
private fun GroupMemberSearchFieldSlot(inputs: GroupDetailsMembersInputs) {
    val memberSearchOpen by inputs.searchOpenState
    var memberQuery by inputs.queryState
    val memberSearchCollapse = rememberSearchCollapse(memberSearchOpen)
    if (memberSearchOpen || memberSearchCollapse.closing) {
        Box(Modifier.fillMaxWidth().searchCollapseHost(memberSearchCollapse)) {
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
            } else {
                val heightDp =
                    with(LocalDensity.current) { memberSearchCollapse.hostHeightPx.toDp() }
                Spacer(Modifier.fillMaxWidth().height(heightDp))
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
        Text(
            stringResource(R.string.no_matches),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier
                    .padding(horizontal = Dimens.spaceLg)
                    .testTag("chat_info.member_no_matches")
                    .semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (memberResolution.canRetry) {
            TextButton(onClick = { memberSearchRetry++ }) { Text(stringResource(R.string.retry)) }
        }
    }
}
