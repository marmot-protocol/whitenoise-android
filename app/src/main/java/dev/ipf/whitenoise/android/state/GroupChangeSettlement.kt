package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation.SetAdmin

/**
 * Whether MDK took a change of members or roles that no relay has confirmed. Only a published change is done. MDK
 * keeps any other and publishes it later by itself, so it has not failed either and must never be sent again. The
 * group on this device cannot tell: MDK takes people off its list as soon as it accepts their removal, and shows a new
 * role only once a relay has it.
 */
internal fun groupChangeStillSending(reply: GroupMutationResultFfi): Boolean {
    val disposition = reply.summary.acceptDisposition
    return disposition != SendAcceptDispositionFfi.PUBLISHED
}

/**
 * Whether MDK took a change whose call ended in [failure], so that only the reply was lost. It did when the group on
 * this device shows the change, as [shown] says. MDK takes nothing of a change that it refuses, and a roster that
 * changed during the device question stops the call before it is made again, so someone else made the change that
 * shows after those. A removal that MDK took is still being sent, while a role that shows is done.
 */
internal fun groupChangeTaken(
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
 * Whether a role change that ended in [failure] is done after all. The group is read again first, so the chat shows the
 * roles as they are now. False once [owner] left the screen.
 */
internal suspend fun ConversationController.roleChangeDoneWithoutReply(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    failure: Throwable,
): Boolean =
    withRosterChangeAuthority(owner, refresh = true, unavailable = false) {
        groupChangeTaken(failure, shown = authoritativeAdminRoleMatches(change))
    }

/**
 * Reports a promotion from a profile that ended in [failure], and returns the notice when it is done after all. The
 * chat list shows the group read again, unless it knows a newer one. Says nothing once [stillCurrent] is no longer
 * true.
 */
internal suspend fun WhiteNoiseAppState.presentProfilePromotionFailure(
    accountRef: String,
    groupIdHex: String,
    target: String,
    failure: Throwable,
    stillCurrent: () -> Boolean,
): TransientNotice? {
    val details = readGroupBackForProfile(accountRef, groupIdHex, stillCurrent)
    if (!stillCurrent()) return null
    if (groupChangeTaken(failure, shown = details?.showsAdmin(target) == true)) {
        return presentConversationTransient(accountRef, groupIdHex, R.string.toast_admin_added)
    }
    presentFailure(R.string.toast_couldnt_update_admin, "PROFILE_GROUP_ADMIN_UPDATE", failure)
    return null
}

/** Whether [memberIdHex] is in the group as an admin. */
private fun GroupDetailsFfi.showsAdmin(memberIdHex: String): Boolean =
    members.any { it.memberIdHex.equals(memberIdHex, ignoreCase = true) } &&
        group.admins.any { it.equals(memberIdHex, ignoreCase = true) }
