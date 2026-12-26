package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig

internal enum class ManagementSnapshotRead {
    APPLIED,
    SUPERSEDED,
    UNAVAILABLE,
}

/**
 * Distinguishes a superseded successful read from a failed read or a changed owner. [stillOwned] narrows that owner for
 * a caller who knows more about it than the account's name, and [mayList] says whether the chat list takes the answer.
 */
internal suspend fun ConversationController.readManagementSnapshot(
    stillOwned: () -> Boolean = { true },
    mayList: () -> Boolean = { true },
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
    var result = ManagementSnapshotRead.SUPERSEDED
    managementStateLifetime.runIfCurrent(requestToken) {
        val superseded = mutationPresentation.groupAuthorityEpoch != authorityEpoch || group != startingGroup
        result =
            when {
                !stillOwned() || !ownsManagementRead(account, groupId, runtimeGeneration) ->
                    ManagementSnapshotRead.UNAVAILABLE
                superseded || !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ->
                    ManagementSnapshotRead.SUPERSEDED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState, mayList()) ->
                    ManagementSnapshotRead.APPLIED
                else -> ManagementSnapshotRead.UNAVAILABLE
            }
    }
    return if (result == ManagementSnapshotRead.SUPERSEDED &&
        !ownsManagementRead(account, groupId, runtimeGeneration)
    ) {
        ManagementSnapshotRead.UNAVAILABLE
    } else {
        result
    }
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
    var epoch = mutationPresentation.groupAuthorityEpoch
    var read = ManagementSnapshotRead.SUPERSEDED
    var reads = 0
    while (read == ManagementSnapshotRead.SUPERSEDED && reads < MAX_ROSTER_AUTHORITY_READS && stillWanted()) {
        epoch = mutationPresentation.groupAuthorityEpoch
        read = readRosterAuthority(stillWanted)
        reads += 1
    }
    return read == ManagementSnapshotRead.APPLIED &&
        mutationPresentation.groupAuthorityEpoch != epoch &&
        stillWanted()
}

/**
 * One read for a change of members or roles, which can outlast its chat. An answer is dropped once [stillWanted] is no
 * longer true, also when the account came back meanwhile. No chat may be left to correct the chat list later, so the
 * list keeps whatever it learned while the answer was on its way.
 */
private suspend fun ConversationController.readRosterAuthority(stillWanted: () -> Boolean): ManagementSnapshotRead {
    val visit = appState.accountSwitchHandoff.capture()
    val chats = conversationAccountRef?.let(appState.attachedChatList::forAccount)

    suspend fun read(listing: ListedGroupRead?): ManagementSnapshotRead =
        readManagementSnapshot(stillWanted) {
            appState.accountSwitchHandoff.isCurrent(visit) &&
                chats === conversationAccountRef?.let(appState.attachedChatList::forAccount) &&
                listing?.accepts() != false
        }

    if (chats == null) return read(null)
    return ListedGroupRead(chats, group.groupIdHex).use { read(it) }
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
