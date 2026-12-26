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
    val activeAccount = appState.activeAccountRef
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
                !stillOwned() || !ownsManagementRead(account, groupId, activeAccount, runtimeGeneration) ->
                    ManagementSnapshotRead.UNAVAILABLE
                superseded || !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ->
                    ManagementSnapshotRead.SUPERSEDED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState, mayList()) ->
                    ManagementSnapshotRead.APPLIED
                else -> ManagementSnapshotRead.UNAVAILABLE
            }
    }
    return if (result == ManagementSnapshotRead.SUPERSEDED &&
        !ownsManagementRead(account, groupId, activeAccount, runtimeGeneration)
    ) {
        ManagementSnapshotRead.UNAVAILABLE
    } else {
        result
    }
}

/**
 * The same read for a change of members or roles, which can outlast its chat. An answer is dropped once [stillOwned] is
 * no longer true, also when the account came back meanwhile. No chat may be left to correct the chat list later, so the
 * list keeps whatever it learned while the answer was on its way.
 */
internal suspend fun ConversationController.readRosterAuthority(stillOwned: () -> Boolean): ManagementSnapshotRead {
    val chats = conversationAccountRef?.let(appState.attachedChatList::forAccount)
    val listing = chats?.let { ListedGroupRead(it, group.groupIdHex) }
    return listing.use { readManagementSnapshot(stillOwned, mayList = { listing?.accepts() != false }) }
}

/** Allows a fresh read only while the same controller, account and group still own the result. */
private fun ConversationController.ownsManagementRead(
    account: String,
    groupId: String,
    activeAccount: String?,
    runtimeGeneration: Int,
): Boolean =
    !controllerCleared &&
        !isAccountTeardownRequested() &&
        appState.runtimeGeneration == runtimeGeneration &&
        appState.activeAccountRef == activeAccount &&
        matchesConversation(account, groupId)
