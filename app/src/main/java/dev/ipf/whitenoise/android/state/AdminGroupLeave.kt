package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** MDK can promote a member before committing their leave, so every native leave can require consent. */
internal suspend fun WhiteNoiseAppState.leaveGroupWithAdmission(
    account: String,
    groupId: String,
    @StringRes actionLabel: Int = R.string.leave_chat,
): SendSummaryFfi =
    runGroupChange(account, groupId, actionLabel = actionLabel) {
        marmotIo { leaveGroup(account, groupId) }
    }

/** MDK can promote a member before committing their leave, so every native leave can require consent. */
internal suspend fun WhiteNoiseAppState.leaveWithAdmission(
    account: String,
    groupId: String,
    @StringRes actionLabel: Int = R.string.leave_chat,
): Boolean {
    leaveGroupWithAdmission(account, groupId, actionLabel)
    return true
}

/** Let MDK perform the atomic admin leave whenever the current account has that capability. */
internal suspend fun WhiteNoiseAppState.leaveAsAdmin(
    account: String,
    groupId: String,
    demoteAndLeave: suspend () -> Unit,
): Boolean {
    val management = marmotIo { groupManagementState(account, groupId) }
    return when {
        management.canLeave -> leaveWithAdmission(account, groupId, R.string.group_action_step_down_and_leave)
        management.requiresSelfDemoteBeforeLeave && !management.isLastAdmin -> {
            demoteAndLeave()
            true
        }
        else -> {
            when {
                management.leaveRequestPending ->
                    presentTransient(
                        R.string.toast_leave_not_confirmed_history_kept,
                        kind = TransientNoticeKind.Information,
                    )
                management.isLastAdmin ->
                    present(R.string.toast_make_another_admin_before_leaving, R.string.toast_group_needs_admin)
                else -> presentTransient(R.string.toast_couldnt_leave_chat, kind = TransientNoticeKind.Information)
            }
            false
        }
    }
}

/** Select local dissolution, native admin departure, or ordinary leave under the group commit lock. */
internal suspend fun ConversationController.leaveWithRoster(
    account: String,
    soleMember: Boolean,
    activeAccountIdHex: String?,
    onDemoted: () -> Unit,
): Boolean =
    when {
        soleMember -> {
            appState.deleteGroupLocalWithClientCleanup(account, group.groupIdHex)
            true
        }
        GroupProjector.isAdminRef(group, activeAccountIdHex) ->
            appState.leaveAsAdmin(account, group.groupIdHex) { demoteThenLeave(account, onDemoted) }
        else -> appState.leaveWithAdmission(account, group.groupIdHex)
    }

/**
 * Steps [account] down as admin, then leaves, asking first if MDK holds the step-down back. The question stays
 * cancellable; once the step-down starts, it, [onDemoted] and the leave run to completion together.
 */
internal suspend fun ConversationController.demoteThenLeave(
    account: String,
    onDemoted: () -> Unit,
) {
    appState.runGroupChange(account, group.groupIdHex, actionLabel = R.string.group_action_step_down_and_leave) {
        withContext(NonCancellable) {
            val demoteResult =
                appState.marmotIo(MarmotTraceSection.SELF_DEMOTE_ADMIN) {
                    selfDemoteAdminDetailed(account, group.groupIdHex)
                }
            onDemoted()
            applyMutationDetails(account, demoteResult.details)
            appState.marmotIo { leaveGroup(account, group.groupIdHex) }
        }
    }
}
