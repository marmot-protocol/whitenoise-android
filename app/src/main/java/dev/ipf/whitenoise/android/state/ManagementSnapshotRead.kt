package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.state.MemberRead.REFRESH

internal enum class ManagementSnapshotRead {
    APPLIED,
    SUPERSEDED,
    LIST_CHANGED,
    UNAVAILABLE,
}

/**
 * Rejects a read when [stillOwned] no longer holds. A newer roster observed by [listing] supersedes the answer
 * before either the conversation or the chat list can apply it.
 */
private suspend fun ConversationController.readManagementSnapshot(
    stillOwned: () -> Boolean,
    listing: ListedGroupRead?,
    read: MemberRead,
): ManagementSnapshotRead {
    val account = conversationAccountRef ?: return ManagementSnapshotRead.UNAVAILABLE
    val requestToken = managementStateLifetime.advance()
    val authorityEpoch = mutationPresentation.groupAuthorityEpoch
    val rosterGeneration = memberRosterRefreshGeneration.capture()
    val runtimeGeneration = appState.runtimeGeneration
    val groupId = group.groupIdHex
    val startingGroup = group
    val refreshed =
        runCatchingCancellable { groupSnapshotReader(account, groupId) }.getOrElse {
            if (BuildConfig.DEBUG) Log.w("DMConversation", "management state refresh failed", it)
            return ManagementSnapshotRead.UNAVAILABLE
        }
    val returnedGroupId = refreshed.details.group.groupIdHex
    if (!returnedGroupId.equals(groupId, ignoreCase = true) ||
        !refreshed.managementState.myAccountIdHex.equals(conversationAccountIdHex, ignoreCase = true)
    ) {
        return ManagementSnapshotRead.UNAVAILABLE
    }
    if (!stillOwned() || !ownsManagementRead(account, groupId, runtimeGeneration)) {
        return ManagementSnapshotRead.UNAVAILABLE
    }
    var result = ManagementSnapshotRead.SUPERSEDED
    managementStateLifetime.runIfCurrent(requestToken) {
        val superseded = mutationPresentation.groupAuthorityEpoch != authorityEpoch || group != startingGroup
        result =
            when {
                superseded || !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ->
                    ManagementSnapshotRead.SUPERSEDED
                listing?.accepts() == false -> ManagementSnapshotRead.LIST_CHANGED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState, read) ->
                    ManagementSnapshotRead.APPLIED
                else -> ManagementSnapshotRead.UNAVAILABLE
            }
    }
    return result
}

/**
 * How many reads one member change makes before it gives up. A landed invitation refreshes the group three times in a
 * row (the group row, the roster and open Group details), and each refresh can overtake one read.
 */
internal const val MAX_ROSTER_AUTHORITY_READS = 5

/**
 * Reads the group until this caller's own snapshot is applied, so a refresh that overtakes one read never refuses a
 * member change. Someone else's snapshot is never taken for this caller's. Returns false when a read fails, the change
 * is no longer wanted, or [MAX_ROSTER_AUTHORITY_READS] reads were all overtaken. Called inside the group commit lock.
 */
internal suspend fun ConversationController.refreshRosterAuthority(stillWanted: () -> Boolean = { true }): Boolean =
    refreshListedSnapshot(forMutation = true, stillWanted = stillWanted)

/**
 * Both callers retry a read overtaken by the chat list. Chat Info must yield to a newer conversation
 * refresh or edit, while a mutation needs a fresh read of its own before using the permissions.
 */
internal suspend fun ConversationController.refreshListedSnapshot(
    forMutation: Boolean,
    stillWanted: () -> Boolean = { true },
): Boolean {
    val visit = appState.accountSwitchHandoff.capture()
    val chats = conversationAccountRef?.let(appState.attachedChatList::forAccount)
    val stillOwned = {
        stillWanted() &&
            appState.accountSwitchHandoff.isCurrent(visit) &&
            chats === conversationAccountRef?.let(appState.attachedChatList::forAccount)
    }
    var epoch: Long
    var reads = 0
    var read: ManagementSnapshotRead
    if (!stillOwned()) return false
    do {
        epoch = mutationPresentation.groupAuthorityEpoch
        read = readListedRoster(chats, stillOwned, REFRESH)
        reads += 1
    } while (read.needsRetry(forMutation) && reads < MAX_ROSTER_AUTHORITY_READS && stillOwned())
    return read == ManagementSnapshotRead.APPLIED &&
        stillOwned() &&
        (!forMutation || mutationPresentation.groupAuthorityEpoch != epoch)
}

/** Each attempt claims the current list roster until the snapshot has been checked and applied. */
private suspend fun ConversationController.readListedRoster(
    chats: ChatsController?,
    stillOwned: () -> Boolean,
    read: MemberRead,
): ManagementSnapshotRead =
    if (chats == null) {
        readManagementSnapshot(stillOwned, null, read)
    } else {
        ListedGroupRead(chats, group.groupIdHex).use { readManagementSnapshot(stillOwned, it, read) }
    }

/** Only mutations must repeat a read already superseded by another conversation action. */
private fun ManagementSnapshotRead.needsRetry(forMutation: Boolean): Boolean =
    this == ManagementSnapshotRead.LIST_CHANGED || (forMutation && this == ManagementSnapshotRead.SUPERSEDED)

/** Allows a fresh read only while the same controller, account and group still own the result. */
private fun ConversationController.ownsManagementRead(
    account: String,
    groupId: String,
    runtimeGeneration: Int,
): Boolean =
    !controllerCleared &&
        !isAccountTeardownRequested() &&
        appState.runtimeGeneration == runtimeGeneration &&
        matchesConversation(account, groupId)

/**
 * Retry only superseded membership reads, never the cancellation. Chat Info can take the token without
 * proving membership even after MDK accepts the cancellation. Stop once another read settles the leave
 * or the roster read limit is reached, so repeated interruptions return control to the user.
 */
internal suspend fun ConversationController.readAfterCancellation(
    account: String,
    groupId: String,
) {
    val chats = appState.attachedChatList.forAccount(account)
    val stillOwned = {
        ownsBlockedLeaveAction(account, groupId) && chats === appState.attachedChatList.forAccount(account)
    }
    repeat(MAX_ROSTER_AUTHORITY_READS) { attempt ->
        if (attempt > 0) kotlinx.coroutines.yield()
        if (!stillOwned() || blockedLeave == BlockedLeave.NONE) return
        if (!readListedRoster(chats, stillOwned, MemberRead.AFTER_CANCEL).needsRetry(forMutation = true)) return
    }
}
