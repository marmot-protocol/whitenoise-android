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
                !ownsManagementRead(account, groupId, runtimeGeneration) ->
                    ManagementSnapshotRead.UNAVAILABLE
                superseded || !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ->
                    ManagementSnapshotRead.SUPERSEDED
                applyManagementSnapshot(account, refreshed.details, refreshed.managementState, read) ->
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
        read = readManagementSnapshot()
        reads += 1
    }
    return read == ManagementSnapshotRead.APPLIED &&
        mutationPresentation.groupAuthorityEpoch != epoch &&
        stillWanted()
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

/**
 * Retry only superseded membership reads, never the cancellation. Chat Info can take the token without
 * proving membership even after MDK accepts the cancellation. Stop once another read settles the leave
 * or the roster read limit is reached, so repeated interruptions return control to the user.
 */
internal suspend fun ConversationController.readAfterCancellation(
    account: String,
    groupId: String,
) {
    repeat(MAX_ROSTER_AUTHORITY_READS) { attempt ->
        if (attempt > 0) kotlinx.coroutines.yield()
        if (!ownsBlockedLeaveAction(account, groupId) || blockedLeave == BlockedLeave.NONE) return
        if (readManagementSnapshot(MemberRead.AFTER_CANCEL) != ManagementSnapshotRead.SUPERSEDED) return
    }
}
