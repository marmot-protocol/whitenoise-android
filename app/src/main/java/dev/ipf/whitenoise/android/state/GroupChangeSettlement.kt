package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.MarmotKitException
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
 * lost. It did when the group on this device already shows the change, as [shown] says. MDK refuses a missing member
 * before it takes anything, and a roster that changed during the device question stops the call before it is made
 * again, so someone else made the change that shows after those.
 */
internal fun groupChangeStillSending(
    failure: Throwable,
    shown: Boolean,
): Boolean = shown && failure !is MarmotKitException.MemberNotInGroup && failure !is QueuedRosterChangedException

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

/** The notice above while it is the latest one and belongs to [groupIdHex], for a page outside that chat. */
internal fun WhiteNoiseAppState.groupChangeStillSendingNotice(groupIdHex: String?): TransientNotice? =
    transientNotice?.takeIf {
        it.title == AppText.Resource(R.string.group_pending_commit_sending_title) &&
            it.conversation == groupIdHex?.let { id -> ConversationNoticeDestination(activeAccountRef.orEmpty(), id) }
    }

/** Settles [count] queue entries as still being sent, with one notice. The next change reads the roster first. */
internal fun ConversationController.stillSendingRosterChange(
    owner: GroupRosterQueueOwner,
    count: Int = 1,
): GroupRosterChangeResult {
    if (ownsRosterChange(owner)) appState.presentGroupChangeStillSending(owner.accountRef, owner.groupIdHex)
    return GroupRosterChangeResult(List(count) { false }, authorityUncertain = true, stillSending = true)
}

/** Shows [result] and settles its [count] queue entries when MDK keeps the change. Null when a relay has it. */
internal fun ConversationController.settleKeptRosterChange(
    owner: GroupRosterQueueOwner,
    result: GroupMutationResultFfi,
    count: Int = 1,
): GroupRosterChangeResult? {
    if (!groupChangeStillSending(result)) return null
    if (ownsRosterChange(owner)) applyMutationDetails(owner.accountRef, result.details)
    return stillSendingRosterChange(owner, count)
}

/** Reads the group again after a role change ended in [failure], to learn whether MDK took [change] all the same. */
internal suspend fun WhiteNoiseAppState.roleChangeStillSending(
    accountRef: String,
    groupIdHex: String,
    change: SetAdmin,
    failure: Throwable,
): Boolean {
    val details = runCatchingCancellable { marmotIo { groupDetails(accountRef, groupIdHex) } }.getOrNull()
    val shown = details?.group?.admins?.any { it.equals(change.memberIdHex, ignoreCase = true) } == change.admin
    return groupChangeStillSending(failure, shown)
}

/** Reports a role change that ended in [failure], as failed unless MDK may still be sending it. Returns false. */
internal suspend fun ConversationController.presentRoleChangeFailure(
    accountRef: String,
    change: SetAdmin,
    failure: Throwable,
    @StringRes title: Int,
    operationCode: String,
): Boolean {
    if (appState.roleChangeStillSending(accountRef, group.groupIdHex, change, failure)) {
        return presentAdminCommitOutcome(GroupAdministrationCommitOutcome.STILL_SENDING, change.admin)
    }
    recordMutationFailure(title, operationCode, failure)
    return false
}

/** The same for a role change made from a profile. Says nothing once [stillCurrent] is no longer true. */
internal suspend fun WhiteNoiseAppState.presentProfileRoleFailure(
    accountRef: String,
    groupIdHex: String,
    change: SetAdmin,
    failure: Throwable,
    stillCurrent: () -> Boolean,
): TransientNotice? {
    val stillSending = stillCurrent() && roleChangeStillSending(accountRef, groupIdHex, change, failure)
    return when {
        !stillCurrent() -> null
        stillSending -> presentGroupChangeStillSending(accountRef, groupIdHex)
        else -> {
            presentFailure(R.string.toast_couldnt_update_admin, "PROFILE_GROUP_ADMIN_UPDATE", failure)
            null
        }
    }
}
