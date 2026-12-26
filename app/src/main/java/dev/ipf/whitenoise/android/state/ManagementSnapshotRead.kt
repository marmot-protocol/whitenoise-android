package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.state.MemberRead.REFRESH

internal enum class ManagementSnapshotRead {
    APPLIED,
    SUPERSEDED,
    UNAVAILABLE,
}

/** Distinguishes a superseded successful read from a failed read or a changed owner. */
internal suspend fun ConversationController.readManagementSnapshot(read: MemberRead = REFRESH): ManagementSnapshotRead {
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
                !ownsManagementRead(account, groupId, activeAccount, runtimeGeneration) ->
                    ManagementSnapshotRead.UNAVAILABLE
                superseded || !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ->
                    ManagementSnapshotRead.SUPERSEDED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState, read) ->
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

/** Chat Info can take the read token, but its ordinary refresh cannot settle a lost cancellation reply. */
internal suspend fun ConversationController.readAfterCancellation(
    account: String,
    groupId: String,
) {
    while (readManagementSnapshot(MemberRead.AFTER_CANCEL) == ManagementSnapshotRead.SUPERSEDED) {
        kotlinx.coroutines.yield()
        if (!ownsBlockedLeaveAction(account, groupId) || !blockedLeave.isOutstanding) return
    }
}
