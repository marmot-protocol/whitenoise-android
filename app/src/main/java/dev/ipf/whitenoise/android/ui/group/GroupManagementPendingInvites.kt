package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

internal const val GROUP_MANAGEMENT_PENDING_TAG = "group_management.pending"

/** The people Members lists as pending, newest local invitation first, or none until the roster is ready. */
@Composable
internal fun rememberManagementPendingInvites(inputs: GroupDetailsOverviewInputs): List<GroupPendingInvite> {
    val pending =
        rememberGroupPendingInvites(
            shown = inputs.sheets.addMember.rosterReady,
            controller = inputs.sheets.controller,
            inviteDeliveries = inputs.members.inviteDeliveries,
        )
    val (waiting, local) = pending.partition { it.queued }
    return local.asReversed() + waiting
}

/**
 * Adds the rows and invite plan cards Members shows for [invites], with the same copy and remove actions, or nothing
 * while the group waits on nobody.
 */
internal fun LazyListScope.groupManagementPendingInvites(
    inputs: GroupDetailsOverviewInputs,
    invites: List<GroupPendingInvite>,
) {
    val plans =
        inputs.members.invites.plans
            ?.takeIf { inputs.sheets.addMember.rosterReady }
    if (invites.isEmpty() && plans?.presentation?.cards.isNullOrEmpty()) return
    item(key = "pending_invites") {
        Column(Modifier.testTag(GROUP_MANAGEMENT_PENDING_TAG)) {
            invites.forEach { invite ->
                key(invite.queued, invite.memberRef) { inputs.members.pendingInvite(invite) }
            }
            GroupInvitePlanCards(plans) { inputs.clipboard.copy(it) }
        }
    }
}
