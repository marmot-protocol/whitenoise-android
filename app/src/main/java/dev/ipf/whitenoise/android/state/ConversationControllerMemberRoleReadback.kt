package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation.SetAdmin

/**
 * Verifies the requested role after a native reply cannot establish the settled state. A change MDK [accepted] did not
 * fail when only a teardown of its account kept the roster from being read.
 */
internal suspend fun ConversationController.reconcileAdminChange(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    failure: Throwable? = null,
    accepted: Boolean = false,
): GroupRosterChangeResult {
    val confirmed = withRosterChangeAuthority(owner, true, null) { authoritativeAdminRoleMatches(change) }
    if (confirmed == true && (failure == null || groupChangeTaken(failure, shown = true))) {
        if (ownsRosterChange(owner)) {
            presentAdminCommitOutcome(owner, GroupAdministrationCommitOutcome.COMMITTED, change.admin)
        }
        return GroupRosterChangeResult(listOf(true))
    }
    val made = accepted && confirmed == null && !maySendRosterChange(owner)
    if (made) return GroupRosterChangeResult(listOf(false), authorityUncertain = true)
    reportRosterFailure(owner, R.string.toast_couldnt_update_admin) {
        when {
            failure != null -> recordAdminChangeFailure(failure, uncertain = confirmed == null)
            confirmed == null ->
                presentUnconfirmedRosterChange(R.string.toast_couldnt_update_admin, ADMIN_UPDATE_OPERATION)
            else -> presentRosterChanged(R.string.toast_couldnt_update_admin)
        }
    }
    return GroupRosterChangeResult(listOf(false), authorityUncertain = confirmed == null)
}

/** Reads back only an invoked role change and retains the native failure when it did not settle. */
internal suspend fun ConversationController.failedAdminChange(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    invoked: Boolean,
    failure: Throwable,
): GroupRosterChangeResult {
    if (!keepsRosterChange(owner)) return GroupRosterChangeResult(listOf(false))
    if (invoked) return reconcileAdminChange(owner, change, failure)
    reportRosterFailure(owner, R.string.toast_couldnt_update_admin) {
        recordAdminChangeFailure(failure, uncertain = false)
    }
    return GroupRosterChangeResult(listOf(false))
}

internal const val ADMIN_UPDATE_OPERATION = "GROUP_MEMBER_ADMIN_UPDATE"

/** Preserves the original cause and distinguishes an unreadable outcome after native handoff. */
private fun ConversationController.recordAdminChangeFailure(
    failure: Throwable,
    uncertain: Boolean,
) {
    val detail = if (uncertain) R.string.toast_group_member_change_unconfirmed else R.string.error_try_again
    recordMutationFailure(
        R.string.toast_couldnt_update_admin,
        ADMIN_UPDATE_OPERATION,
        failure,
        AppText.Resource(detail),
    )
}

/** Requires a verified member and the exact reviewed role. */
internal fun ConversationController.authoritativeAdminRoleMatches(change: SetAdmin): Boolean {
    val member = members.singleOrNull { it.memberIdHex.equals(change.memberIdHex, ignoreCase = true) } ?: return false
    return membersVerified && GroupProjector.isAdmin(group, member) == change.admin
}

/** Explains a refused role change. One that already matches the roster needs no notice. */
internal fun ConversationController.presentAdminRefusal(
    owner: GroupRosterQueueOwner,
    refusal: GroupAdministrationCommitOutcome,
    adminAdded: Boolean,
) {
    if (refusal == GroupAdministrationCommitOutcome.NO_CHANGE) return
    reportRosterFailure(owner, R.string.toast_couldnt_update_admin) {
        presentAdminCommitOutcome(owner, refusal, adminAdded)
    }
}
