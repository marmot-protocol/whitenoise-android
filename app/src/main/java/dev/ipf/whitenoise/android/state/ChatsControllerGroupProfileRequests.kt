package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.GroupProjector

/** Requests the pending-invite welcomer profile that a chat-list row renders, gated on host start. */
internal fun ChatsController.requestGroupProfiles(group: AppGroupRecordFfi) {
    if (!group.pendingConfirmation) return
    val selfIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
    val inviter = GroupProjector.inviteAccount(group, otherMemberAccount = null, selfAccountIdHex = selfIdHex) ?: return
    requestProfilesWhenHostStarted(listOf(inviter))
}

/** Runs a row's sender and pending-invite profile refresh only while the host Activity is started. */
internal fun ChatsController.requestChatRowProfilesIfHostStarted(
    row: ChatListRowFfi,
    requestGroup: () -> Unit,
) {
    if (!presentationLifetime.isHostStarted) {
        pendingStoppedProfileRefresh = true
        return
    }
    row.lastMessage?.sender?.let(appState::requestProfile)
    requestGroup()
}

/**
 * Requests group profiles only for rows in the retained chat-list window while the host is started.
 * A group with no row is not drawn, and a row entering the window later requests its group's profiles
 * through [requestChatRowProfiles], so bind never fans out over every group the account holds.
 */
internal fun ChatsController.requestWindowGroupProfiles() {
    val windowGroups =
        groupRecordsById.values
            .filter { chatRowsByGroup.containsKey(chatRowKey(it.groupIdHex)) }
    if (!presentationLifetime.isHostStarted) {
        if (windowGroups.isNotEmpty()) pendingStoppedProfileRefresh = true
        return
    }
    windowGroups.forEach(::requestGroupProfiles)
}

/** Requests chat-list-rendered roster profiles (unnamed DM peer or pending inviter) while the host is started. */
internal fun ChatsController.requestChatListRosterProfiles(
    groupIdHex: String,
    members: List<AppGroupMemberRecordFfi>,
    activeAccountIdHex: String?,
) {
    val ids = chatListDisplayedMemberProfileIds(groupIdHex, members, activeAccountIdHex)
    if (ids.isNotEmpty()) requestProfilesWhenHostStarted(ids)
}

/** Replays deferred DM/invite peer profile refreshes for cached window rosters after host start. */
internal fun ChatsController.requestWindowDirectPeerProfiles() {
    val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
    chatRowsByGroup.values.forEach { row ->
        memberCacheByGroup[row.groupIdHex]?.let { members ->
            requestChatListRosterProfiles(row.groupIdHex, members, activeAccountIdHex)
        }
    }
}

/**
 * Computes the minimal set of member pubkeys rendered by a chat-list row for [groupIdHex]:
 * at most one peer for an unnamed 2-person DM or a pending invite without a distinct welcomer.
 * Named groups and 3+ member groups never render member lists on the chat list.
 */
internal fun ChatsController.chatListDisplayedMemberProfileIds(
    groupIdHex: String,
    members: List<AppGroupMemberRecordFfi>,
    activeAccountIdHex: String?,
): List<String> {
    val other = GroupProjector.otherMemberAccount(members, activeAccountIdHex)?.takeIf(String::isNotBlank)
    val memberCount = GroupProjector.uniqueMemberCount(members)
    val group = groupRecordsById[groupIdHex]
    val row = chatRowsByGroup[chatRowKey(groupIdHex)]
    val displayedPeer =
        when {
            group != null && group.pendingConfirmation ->
                GroupProjector.inviteAccount(group, other, activeAccountIdHex)
            group != null ->
                other.takeIf { GroupProjector.isUnnamed(group.name) && memberCount == DIRECT_CHAT_PEER_MEMBER_COUNT }
            row != null && row.pendingConfirmation -> other
            row != null ->
                other.takeIf { GroupProjector.isUnnamed(row.groupName) && memberCount == DIRECT_CHAT_PEER_MEMBER_COUNT }
            else -> other.takeIf { memberCount == DIRECT_CHAT_PEER_MEMBER_COUNT }
        }
    return listOfNotNull(displayedPeer)
}

/** Requests [accountIdHexes] only while a shell Activity is started; otherwise defers catch-up to start. */
internal fun ChatsController.requestProfilesWhenHostStarted(accountIdHexes: Iterable<String>) {
    val ids =
        accountIdHexes
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
    if (ids.isEmpty()) return
    if (!presentationLifetime.isHostStarted) {
        pendingStoppedProfileRefresh = true
        return
    }
    appState.requestProfiles(ids)
}

private const val DIRECT_CHAT_PEER_MEMBER_COUNT = 2
