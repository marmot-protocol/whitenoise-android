package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.GroupProjector

internal fun sharedChatListItemsWith(
    items: Iterable<ChatListItem>,
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
): List<ChatListItem> {
    val active = activeAccountIdHex?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
    val target = targetAccountIdHex.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
    return items
        .filter { item ->
            val snapshot = item.memberSnapshot ?: return@filter false
            snapshot.containsAccount(active) && snapshot.containsAccount(target)
        }.distinctBy { it.group.groupIdHex.lowercase() }
}

internal fun profileAddableGroupItems(
    items: Iterable<ChatListItem>,
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
): List<ChatListItem> =
    profileAddableGroupsState(
        items = items,
        targetAccountIdHex = targetAccountIdHex,
        activeAccountIdHex = activeAccountIdHex,
    ).groups

internal enum class ProfileGroupPickerLoadState {
    READY,
    LOADING,
    FAILED,
}

internal data class ProfileGroupPickerState(
    val groups: List<ChatListItem>,
    val pendingGroupIds: Set<String>,
    val loadState: ProfileGroupPickerLoadState,
) {
    companion object {
        fun empty(): ProfileGroupPickerState =
            ProfileGroupPickerState(
                groups = emptyList(),
                pendingGroupIds = emptySet(),
                loadState = ProfileGroupPickerLoadState.READY,
            )
    }
}

/** Groups the active account is in and the target is not. */
internal fun profileAddableGroupsState(
    items: Iterable<ChatListItem>,
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
    failedGroupIds: Set<String> = emptySet(),
): ProfileGroupPickerState =
    buildProfileGroupPickerState(
        items,
        targetAccountIdHex,
        activeAccountIdHex,
        failedGroupIds,
    ) { _, snapshot, active, target ->
        snapshot.containsAccount(active) && !snapshot.containsAccount(target)
    }

/** Groups both accounts are in where the target is not yet an admin. */
internal fun profilePromotableGroupsState(
    items: Iterable<ChatListItem>,
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
    failedGroupIds: Set<String> = emptySet(),
): ProfileGroupPickerState =
    buildProfileGroupPickerState(
        items,
        targetAccountIdHex,
        activeAccountIdHex,
        failedGroupIds,
    ) { item, snapshot, active, target ->
        snapshot.containsAccount(active) &&
            snapshot.containsAccount(target) &&
            !GroupProjector.isAdminRef(item.group, target)
    }

/**
 * Builds the picker state from the non-DM groups the active account administers that [eligible] accepts for the
 * target, with groups still missing a member snapshot reported as loading or failed.
 */
private fun buildProfileGroupPickerState(
    items: Iterable<ChatListItem>,
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
    failedGroupIds: Set<String>,
    eligible: (ChatListItem, GroupMemberSnapshot, String, String) -> Boolean,
): ProfileGroupPickerState {
    val active = activeAccountIdHex?.trim().orEmpty()
    val target = targetAccountIdHex.trim()
    if (active.isEmpty() || target.isEmpty() || active.equals(target, ignoreCase = true)) {
        return ProfileGroupPickerState.empty()
    }
    val candidates =
        items
            .filter { item ->
                !item.group.pendingConfirmation &&
                    !item.removedFromGroup(active) &&
                    !item.isDm() &&
                    GroupProjector.isAdminRef(item.group, active)
            }.distinctBy { it.group.groupIdHex.lowercase() }
    val groups = candidates.filter { item -> item.memberSnapshot?.let { eligible(item, it, active, target) } == true }
    val pendingGroupIds = candidates.filter { it.memberSnapshot == null }.mapTo(linkedSetOf()) { it.group.groupIdHex }
    val normalizedFailures = failedGroupIds.mapTo(mutableSetOf()) { it.lowercase() }
    val loadState =
        when {
            pendingGroupIds.any { it.lowercase() in normalizedFailures } -> ProfileGroupPickerLoadState.FAILED
            pendingGroupIds.isNotEmpty() -> ProfileGroupPickerLoadState.LOADING
            else -> ProfileGroupPickerLoadState.READY
        }
    return ProfileGroupPickerState(groups, pendingGroupIds, loadState)
}

/**
 * How inviting one profile to several groups went: of [attempted] groups, [failures] failed and in [waited] the user
 * chose to wait on a group-change question, so those groups were not invited either. [acceptances] holds MDK's
 * acceptance of each remaining group's invite commit, so a queued or unconfirmed commit is never reported as sending.
 */
internal data class ProfileGroupInviteOutcome(
    val attempted: Int,
    val failures: Int,
    val firstFailure: AppText? = null,
    val waited: Int = 0,
    val acceptances: List<InviteAcceptance> =
        List((attempted - failures - waited).coerceAtLeast(0)) { InviteAcceptance.SENDING },
) {
    val delivered: Int = attempted - failures - waited
    val completedSuccessfully: Boolean = attempted > 0 && failures == 0 && waited == 0
}
