package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig

internal enum class ManagementSnapshotRead {
    APPLIED,
    SUPERSEDED,
    UNAVAILABLE,
}

/**
 * Rejects a read when [stillOwned] no longer holds. A newer roster observed by [listing] supersedes the answer
 * before either the conversation or the chat list can apply it.
 */
internal suspend fun ConversationController.readManagementSnapshot(
    stillOwned: () -> Boolean = { true },
    listing: ListedGroupRead? = null,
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
                listing?.accepts() == false -> ManagementSnapshotRead.SUPERSEDED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState) ->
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
internal suspend fun ConversationController.refreshRosterAuthority(stillWanted: () -> Boolean = { true }): Boolean {
    val visit = appState.accountSwitchHandoff.capture()
    val chats = conversationAccountRef?.let(appState.attachedChatList::forAccount)
    val stillOwned = {
        stillWanted() &&
            appState.accountSwitchHandoff.isCurrent(visit) &&
            chats === conversationAccountRef?.let(appState.attachedChatList::forAccount)
    }
    var epoch = mutationPresentation.groupAuthorityEpoch
    var read = ManagementSnapshotRead.SUPERSEDED
    var reads = 0
    while (read == ManagementSnapshotRead.SUPERSEDED && reads < MAX_ROSTER_AUTHORITY_READS && stillOwned()) {
        epoch = mutationPresentation.groupAuthorityEpoch
        // Each retry observes the latest list state, but must still belong to the original visit.
        read =
            if (chats == null) {
                readManagementSnapshot(stillOwned)
            } else {
                ListedGroupRead(chats, group.groupIdHex).use { readManagementSnapshot(stillOwned, it) }
            }
        reads += 1
    }
    return read == ManagementSnapshotRead.APPLIED &&
        mutationPresentation.groupAuthorityEpoch != epoch &&
        stillOwned()
}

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
