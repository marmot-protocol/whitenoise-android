package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.requestRosterProfiles
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Marks each pending person's row on Group management. */
internal const val GROUP_MANAGEMENT_PENDING_TAG = "group_management.pending"

private const val PENDING_KEY_PREFIX = "pending:"
private const val PENDING_SECTION_KEY = "${PENDING_KEY_PREFIX}section"
private const val PENDING_ROW_KEY_PREFIX = "${PENDING_KEY_PREFIX}row:"
private const val PENDING_PLANS_KEY = "${PENDING_KEY_PREFIX}plans"

/** The people Members lists as pending, newest local invitation first, or none until the roster is ready. */
@Composable
internal fun rememberManagementPendingInvites(inputs: GroupDetailsOverviewInputs): List<GroupPendingInvite> {
    val pending =
        rememberGroupPendingInvites(
            shown = inputs.sheets.addMember.rosterReady,
            controller = inputs.sheets.controller,
            inviteDeliveries = inputs.members.inviteDeliveries,
        )
    if (pending.isNotEmpty()) RosterProfileEffect(inputs.sheets.controller, emptyList(), pending)
    val (waiting, local) = pending.partition { it.queued }
    return local.asReversed() + waiting
}

/**
 * The settings list of Group management. Each item brings the usual gap above itself, while the segmented card rows
 * of [groupManagementPendingInvites] for [pendingInvites] connect directly without an extra list gap between them.
 */
@Composable
internal fun GroupManagementList(
    pendingInvites: List<GroupPendingInvite>,
    content: LazyListScope.() -> Unit,
) {
    val firstPendingKey = pendingInvites.firstOrNull()?.managementKey
    SettingsList(
        contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
        verticalArrangement = Arrangement.Top,
        itemModifier = { key ->
            val pendingRow = (key as? String)?.startsWith(PENDING_ROW_KEY_PREFIX) == true
            val touchesRowAbove = pendingRow && firstPendingKey != null && key != firstPendingKey
            if (touchesRowAbove) Modifier else Modifier.padding(top = WhiteNoiseSpacing.Related)
        },
        content = content,
    )
}

/**
 * Adds a "Pending invitations" section and segmented card rows for [invites] (matching the rest of Group management),
 * plus any active invite plan cards, or nothing while the group waits on nobody. Each person remains a lazy item, so
 * a large invite composes only the rows on screen.
 */
internal fun LazyListScope.groupManagementPendingInvites(
    inputs: GroupDetailsOverviewInputs,
    invites: List<GroupPendingInvite>,
) {
    if (invites.isNotEmpty()) {
        item(key = PENDING_SECTION_KEY) {
            SettingsSection(title = stringResource(R.string.group_management_pending_invitations))
        }
        // Single items, because the settings list does not count items() when it maps keys to positions.
        invites.forEachIndexed { index, invite ->
            item(key = invite.managementKey, contentType = GROUP_MANAGEMENT_PENDING_TAG) {
                ChatInfoMemberCard(
                    index = index,
                    count = invites.size,
                    modifier = Modifier.testTag(GROUP_MANAGEMENT_PENDING_TAG),
                ) {
                    inputs.members.pendingInvite(invite)
                }
            }
        }
    }
    val plans =
        inputs.members.invites.plans
            ?.takeIf { inputs.sheets.addMember.rosterReady }
    if (plans?.presentation?.cards.isNullOrEmpty()) return
    item(key = PENDING_PLANS_KEY) { GroupInvitePlanCards(plans) { inputs.clipboard.copy(it) } }
}

/** The lazy key of this person's row, unique because [groupPendingInvites] lists nobody twice. */
private val GroupPendingInvite.managementKey: String
    get() = "$PENDING_ROW_KEY_PREFIX$queued:$memberRef"

/** Load members and pending invitees together, including when the bound account becomes active again. */
@Composable
internal fun RosterProfileEffect(
    controller: ConversationController,
    members: List<AppGroupMemberRecordFfi>,
    pending: List<GroupPendingInvite>,
) {
    val appState = controller.appState
    val account = controller.conversationAccountRef
    val epoch = appState.profilePresentationEpochForCompose
    LaunchedEffect(appState, account, appState.activeAccountRef, epoch, members, pending) {
        appState.requestRosterProfiles(account, members.map { it.memberIdHex } + pending.map { it.memberRef })
    }
}
