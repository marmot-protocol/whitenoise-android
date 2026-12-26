package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation.SetAdmin

/**
 * Whether MDK took a change of members or roles that no relay has confirmed. Only a published change is done. MDK
 * keeps any other and publishes it later by itself, so it has not failed either and must never be sent again. The
 * group on this device cannot tell: MDK applies the change there at once, while everyone else still sees the group
 * as it was.
 */
internal fun groupChangeStillSending(reply: GroupMutationResultFfi): Boolean {
    val disposition = reply.summary.acceptDisposition
    return disposition != SendAcceptDispositionFfi.PUBLISHED
}

/**
 * The same question for a call that ended in [failure], where MDK may have taken the change although its reply was
 * lost. It did when the group on this device already shows the change, as [shown] says. MDK takes nothing of a change
 * that it refuses, and a roster that changed during the device question stops the call before it is made again, so
 * someone else made the change that shows after those.
 */
internal fun groupChangeStillSending(
    failure: Throwable,
    shown: Boolean,
): Boolean = shown && failure.groupChangeRefusal() == null && failure !is QueuedRosterChangedException

/** The outcome of a role change that MDK answered with this result. */
internal fun GroupMutationResultFfi.adminOutcome(): GroupAdministrationCommitOutcome =
    if (groupChangeStillSending(this)) {
        GroupAdministrationCommitOutcome.STILL_SENDING
    } else {
        GroupAdministrationCommitOutcome.COMMITTED
    }

/** Says in the words of Chat info that a change is still being sent. It has no action, since MDK sends it by itself. */
internal fun WhiteNoiseAppState.presentGroupChangeStillSending(
    accountRef: String,
    groupIdHex: String,
): TransientNotice =
    presentConversationTransient(
        accountRef,
        groupIdHex,
        R.string.group_pending_commit_sending_title,
        AppText.Resource(R.string.group_pending_commit_sending_body),
        TransientNoticeKind.Information,
    )

/** The same notice for a page outside that chat, where the chat's own notices stay unseen. */
internal fun WhiteNoiseAppState.presentGroupChangeStillSendingOutsideChat() =
    presentTransient(
        R.string.group_pending_commit_sending_title,
        AppText.Resource(R.string.group_pending_commit_sending_body),
        TransientNoticeKind.Information,
    )

/**
 * Settles queue entries whose change MDK keeps, with one notice. [submitted] says for each entry whether it was part of
 * that change. One that was not is neither done nor on its way. The next change reads the roster first.
 */
internal fun ConversationController.stillSendingRosterChange(
    owner: GroupRosterQueueOwner,
    submitted: List<Boolean> = listOf(true),
): GroupRosterChangeResult {
    if (ownsRosterChange(owner)) appState.presentGroupChangeStillSending(owner.accountRef, owner.groupIdHex)
    return GroupRosterChangeResult(submitted.map { false }, authorityUncertain = true, stillSending = submitted)
}

/** Shows [result] and settles its entries as [stillSendingRosterChange] does. Null when a relay has the change. */
internal fun ConversationController.settleKeptRosterChange(
    owner: GroupRosterQueueOwner,
    result: GroupMutationResultFfi,
    submitted: List<Boolean> = listOf(true),
): GroupRosterChangeResult? {
    if (!groupChangeStillSending(result)) return null
    if (ownsRosterChange(owner)) applyMutationDetails(owner.accountRef, result.details)
    return stillSendingRosterChange(owner, submitted)
}

/**
 * Reports a role change that ended in [failure]. The group is read again first, so the chat shows the roles as they are
 * now, and the change is still being sent when that includes it. Says nothing once [owner] left the screen. Returns
 * false, since the change is not done either way.
 */
internal suspend fun ConversationController.presentRoleChangeFailure(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    failure: Throwable,
    @StringRes title: Int,
    operationCode: String,
): Boolean {
    val shown =
        withRosterChangeAuthority(owner, refresh = true, unavailable = false, retrySuperseded = true) {
            authoritativeAdminRoleMatches(change)
        }
    if (groupChangeStillSending(failure, shown)) {
        return presentAdminCommitOutcome(owner, GroupAdministrationCommitOutcome.STILL_SENDING, change.admin)
    }
    if (ownsRosterChange(owner)) recordMutationFailure(title, operationCode, failure)
    return false
}

/**
 * The same for a role change made from a profile. The chat list shows the group read again, unless it knows a newer
 * one. Says nothing once [stillCurrent] is no longer true.
 */
internal suspend fun WhiteNoiseAppState.presentProfileRoleFailure(
    accountRef: String,
    groupIdHex: String,
    change: SetAdmin,
    failure: Throwable,
    stillCurrent: () -> Boolean,
): TransientNotice? {
    val details = readGroupBackForProfile(accountRef, groupIdHex, stillCurrent)
    if (!stillCurrent()) return null
    if (groupChangeStillSending(failure, shown = details?.shows(change) == true)) {
        return presentGroupChangeStillSending(accountRef, groupIdHex)
    }
    presentFailure(R.string.toast_couldnt_update_admin, "PROFILE_GROUP_ADMIN_UPDATE", failure)
    return null
}

/** Whether the person is in the group with the role that [change] gives them. */
private fun GroupDetailsFfi.shows(change: SetAdmin): Boolean =
    members.any { it.memberIdHex.equals(change.memberIdHex, ignoreCase = true) } &&
        group.admins.any { it.equals(change.memberIdHex, ignoreCase = true) } == change.admin
