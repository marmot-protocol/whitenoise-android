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

/** Outcome of inviting one profile to several groups. */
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
