package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Marks each pending person's row on Group management. */
internal const val GROUP_MANAGEMENT_PENDING_TAG = "group_management.pending"

private const val PENDING_KEY_PREFIX = "pending:"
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
    val (waiting, local) = pending.partition { it.queued }
    return local.asReversed() + waiting
}

/**
 * The settings list of Group management. Each item brings the usual gap above itself, so the rows of
 * [groupManagementPendingInvites] for [pendingInvites] can touch as they do on Members.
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
            val pending = (key as? String)?.startsWith(PENDING_KEY_PREFIX) == true
            val touchesRowAbove = pending && firstPendingKey != null && key != firstPendingKey
            if (touchesRowAbove) Modifier else Modifier.padding(top = WhiteNoiseSpacing.Related)
        },
        content = content,
    )
}

/**
 * Adds the rows and invite plan cards Members shows for [invites], with the same copy and remove actions, or nothing
 * while the group waits on nobody. Each person is a lazy item, so a large invite composes only the rows on screen.
 */
internal fun LazyListScope.groupManagementPendingInvites(
    inputs: GroupDetailsOverviewInputs,
    invites: List<GroupPendingInvite>,
) {
    // Single items, because the settings list does not count items() when it maps keys to positions.
    invites.forEach { invite ->
        item(key = invite.managementKey, contentType = GROUP_MANAGEMENT_PENDING_TAG) {
            Box(Modifier.testTag(GROUP_MANAGEMENT_PENDING_TAG)) { inputs.members.pendingInvite(invite) }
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
    get() = "$PENDING_KEY_PREFIX$queued:$memberRef"
