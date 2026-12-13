package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException

/** Why a group could not be left in a bulk leave-and-keep-history batch (#5157). */
internal enum class BulkLeaveBlockReason {
    SOLE_MEMBER,
    SOLE_ADMIN,
    LEAVE_BLOCKED_LAST_ADMIN,
    ALREADY_LEFT,
    PENDING_INVITE,
    SUCCESSOR_SKIPPED,
}

/** Preflight decision for one group in a bulk leave-and-keep-history batch. */
internal sealed interface BulkLeavePreparation {
    data object Ready : BulkLeavePreparation

    data object Pending : BulkLeavePreparation

    data class NeedsSuccessor(
        val candidates: List<AppGroupMemberRecordFfi>,
    ) : BulkLeavePreparation

    data class Blocked(
        val reason: BulkLeaveBlockReason,
    ) : BulkLeavePreparation
}

/** Authoritative outcome for one group left with local history retained. */
internal sealed interface BulkLeaveExecutionResult {
    data object Completed : BulkLeaveExecutionResult

    data object Pending : BulkLeaveExecutionResult

    data class Blocked(
        val reason: BulkLeaveBlockReason,
    ) : BulkLeaveExecutionResult

    data object Failed : BulkLeaveExecutionResult
}

/**
 * Preflight one group for bulk leave while retaining local history. Re-reads authoritative native
 * state without mutating anything: sole-member groups are blocked instead of dissolved locally,
 * already-pending leaves report [BulkLeavePreparation.Pending], and sole admins with eligible
 * successors request handover review.
 */
internal suspend fun ChatsController.prepareBulkLeaveKeepHistory(groupIdHex: String): BulkLeavePreparation {
    val binding = captureDepartureBinding() ?: throw CancellationException("Account no longer active")
    val account = binding.account
    val activeId = boundAccountIdHex()
    val row = appState.marmotIo { chatListRow(account, groupIdHex) }
    binding.requireCurrent()
    return row?.bulkLeaveShortCircuit() ?: run {
        val details = chatDepartureGroupDetails(account, groupIdHex)
        binding.requireCurrent()
        if (details == null) {
            check(row == null) { "Native group changed during departure preparation" }
            BulkLeavePreparation.Blocked(BulkLeaveBlockReason.ALREADY_LEFT)
        } else {
            prepareBulkLeaveFromDetails(details, groupIdHex, activeId)
        }
    }
}

/**
 * Leave [groupIdHex] from the chat list while preserving local history. Never deletes local data or
 * dissolves a sole-member group. Rechecks membership, pending leave, and sole-admin rules under the
 * group commit lock before submitting any mutation.
 */
internal suspend fun ChatsController.leaveKeepHistoryFromChatList(
    groupIdHex: String,
    newAdmin: AppGroupMemberRecordFfi? = null,
    onStage: (ChatDepartureStage) -> Unit = {},
): BulkLeaveExecutionResult {
    val binding = captureDepartureBinding()?.takeIf { it.isCurrent() }
    return if (binding == null) {
        BulkLeaveExecutionResult.Failed
    } else {
        val attempt =
            ChatListDepartureAttempt(binding.account, groupIdHex, boundAccountIdHex(), binding.isCurrent, onStage)
        onStage(ChatDepartureStage.CHECKING)
        try {
            executeBulkLeaveLocked(attempt, newAdmin)
        } catch (declined: GroupChangeDeclinedException) {
            throw declined
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            BulkLeaveExecutionResult.Failed
        }
    }
}

private suspend fun ChatsController.executeBulkLeaveLocked(
    attempt: ChatListDepartureAttempt,
    newAdmin: AppGroupMemberRecordFfi?,
): BulkLeaveExecutionResult =
    appState.withGroupCommitLock(attempt.account, attempt.groupId) {
        val row = if (attempt.isCurrent()) appState.marmotIo { chatListRow(attempt.account, attempt.groupId) } else null
        val shortCircuit = if (attempt.isCurrent()) row?.bulkLeaveExecutionShortCircuit(this) else null
        when {
            !attempt.isCurrent() -> BulkLeaveExecutionResult.Failed
            shortCircuit != null -> shortCircuit
            else -> {
                val details = chatDepartureGroupDetails(attempt.account, attempt.groupId)
                when {
                    !attempt.isCurrent() -> BulkLeaveExecutionResult.Failed
                    details == null && row == null ->
                        BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.ALREADY_LEFT)
                    details == null -> BulkLeaveExecutionResult.Failed
                    else ->
                        when (
                            val prepared =
                                prepareBulkLeaveFromDetails(details, attempt.groupId, attempt.activeAccountId)
                        ) {
                            BulkLeavePreparation.Pending -> BulkLeaveExecutionResult.Pending
                            is BulkLeavePreparation.Blocked -> BulkLeaveExecutionResult.Blocked(prepared.reason)
                            BulkLeavePreparation.Ready, is BulkLeavePreparation.NeedsSuccessor -> {
                                val resolution =
                                    requireDepartureRoster(details, attempt.groupId, attempt.activeAccountId)
                                commitBulkLeaveKeepHistory(attempt, resolution, prepared, newAdmin)
                            }
                        }
                }
            }
        }
    }

private suspend fun ChatsController.commitBulkLeaveKeepHistory(
    attempt: ChatListDepartureAttempt,
    resolution: GroupRosterResolution,
    prepared: BulkLeavePreparation,
    newAdmin: AppGroupMemberRecordFfi?,
): BulkLeaveExecutionResult {
    val promoted =
        if (prepared is BulkLeavePreparation.NeedsSuccessor) {
            promoteBulkLeaveSuccessor(attempt, prepared.candidates, newAdmin)
        } else {
            null
        }
    return when {
        prepared is BulkLeavePreparation.NeedsSuccessor && promoted == null ->
            BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.SOLE_ADMIN)
        !attempt.isCurrent() -> BulkLeaveExecutionResult.Failed
        else -> {
            val effective =
                promoted?.let { requireDepartureRoster(it, attempt.groupId, attempt.activeAccountId) } ?: resolution
            val group = effective.applied.group
            val members = effective.applied.members
            attempt.members = members
            when (val submitted = submitBulkLeaveKeepHistory(attempt, group)) {
                is BulkLeaveSubmission.ShortCircuit -> submitted.result
                is BulkLeaveSubmission.Submitted ->
                    settleBulkLeaveKeepHistory(attempt, members, submitted.disposition)
            }
        }
    }
}

private suspend fun ChatsController.promoteBulkLeaveSuccessor(
    attempt: ChatListDepartureAttempt,
    candidates: List<AppGroupMemberRecordFfi>,
    newAdmin: AppGroupMemberRecordFfi?,
): GroupDetailsFfi? =
    if (newAdmin == null || candidates.none { it.memberIdHex.equals(newAdmin.memberIdHex, ignoreCase = true) }) {
        null
    } else {
        val promoted =
            appState.runGroupChange(
                attempt.account,
                attempt.groupId,
                stillWanted = attempt.isCurrent,
                actionLabel = R.string.group_action_transfer_and_leave,
                affectedMemberIds = listOf(newAdmin.memberIdHex),
            ) {
                appState.marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                    promoteAdminDetailed(attempt.account, attempt.groupId, newAdmin.memberIdHex)
                }
            }
        if (attempt.isCurrent()) {
            attempt.onStage(ChatDepartureStage.ADMIN_GRANTED)
            appState.attachedChatList.applyLocalGroupUpdate(promoted.details.group)
        }
        promoted.details
    }

private sealed interface BulkLeaveSubmission {
    data class Submitted(
        val disposition: SendAcceptDispositionFfi,
    ) : BulkLeaveSubmission

    data class ShortCircuit(
        val result: BulkLeaveExecutionResult,
    ) : BulkLeaveSubmission
}

private suspend fun ChatsController.submitBulkLeaveKeepHistory(
    attempt: ChatListDepartureAttempt,
    group: AppGroupRecordFfi,
): BulkLeaveSubmission =
    if (!GroupProjector.isAdminRef(group, attempt.activeAccountId)) {
        val summary = appState.leaveGroupWithAdmission(attempt.account, attempt.groupId)
        BulkLeaveSubmission.Submitted(summary.acceptDisposition)
    } else {
        val management = appState.marmotIo { groupManagementState(attempt.account, attempt.groupId) }
        when {
            !attempt.isCurrent() -> BulkLeaveSubmission.ShortCircuit(BulkLeaveExecutionResult.Failed)
            management.leaveBlocked ->
                BulkLeaveSubmission.ShortCircuit(
                    BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN),
                )
            management.leaveRequestPending -> BulkLeaveSubmission.ShortCircuit(BulkLeaveExecutionResult.Pending)
            management.canLeave -> {
                val summary =
                    appState.leaveGroupWithAdmission(
                        attempt.account,
                        attempt.groupId,
                        R.string.group_action_step_down_and_leave,
                    )
                BulkLeaveSubmission.Submitted(summary.acceptDisposition)
            }
            management.requiresSelfDemoteBeforeLeave && !management.isLastAdmin ->
                BulkLeaveSubmission.Submitted(demoteAndLeaveChat(attempt).acceptDisposition)
            management.isLastAdmin ->
                BulkLeaveSubmission.ShortCircuit(BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.SOLE_ADMIN))
            else -> BulkLeaveSubmission.ShortCircuit(BulkLeaveExecutionResult.Failed)
        }
    }

private suspend fun ChatsController.settleBulkLeaveKeepHistory(
    attempt: ChatListDepartureAttempt,
    members: List<AppGroupMemberRecordFfi>,
    disposition: SendAcceptDispositionFfi,
): BulkLeaveExecutionResult {
    val departureRow =
        if (attempt.isCurrent()) {
            runCatchingCancellable {
                appState.marmotIo { chatListRow(attempt.account, attempt.groupId) }
            }.getOrNull()
        } else {
            null
        }
    val confirmedLeft =
        disposition == SendAcceptDispositionFfi.PUBLISHED &&
            departureRow != null &&
            !departureRow.leaveBlocked &&
            !departureRow.leaveRequestPending &&
            departureRow.selfMembership.isNonMember()
    return when {
        !attempt.isCurrent() -> BulkLeaveExecutionResult.Failed
        departureRow?.leaveBlocked == true -> {
            foldChatRow(departureRow)
            BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN)
        }
        confirmedLeft -> {
            foldChatRow(requireNotNull(departureRow))
            attempt.onStage(ChatDepartureStage.LEFT)
            recordChatListDeparture(attempt.account, attempt.groupId, attempt.activeAccountId, members)
            attempt.onStage(ChatDepartureStage.COMPLETED)
            BulkLeaveExecutionResult.Completed
        }
        else -> {
            departureRow?.let(::foldChatRow)
            BulkLeaveExecutionResult.Pending
        }
    }
}

private fun ChatListRowFfi.bulkLeaveShortCircuit(): BulkLeavePreparation? =
    when {
        leaveBlocked -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN)
        leaveRequestPending -> BulkLeavePreparation.Pending
        pendingConfirmation -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.PENDING_INVITE)
        selfMembership.isNonMember() || lifecycleState == GroupLifecycleStateFfi.DISBANDED || disbanding ->
            BulkLeavePreparation.Blocked(BulkLeaveBlockReason.ALREADY_LEFT)
        else -> null
    }

private fun ChatListRowFfi.bulkLeaveExecutionShortCircuit(controller: ChatsController): BulkLeaveExecutionResult? =
    when {
        leaveBlocked -> {
            controller.foldChatRow(this)
            BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN)
        }
        leaveRequestPending -> {
            controller.foldChatRow(this)
            BulkLeaveExecutionResult.Pending
        }
        pendingConfirmation -> BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.PENDING_INVITE)
        selfMembership.isNonMember() || lifecycleState == GroupLifecycleStateFfi.DISBANDED || disbanding -> {
            controller.foldChatRow(this)
            BulkLeaveExecutionResult.Blocked(BulkLeaveBlockReason.ALREADY_LEFT)
        }
        else -> null
    }

private fun prepareBulkLeaveFromDetails(
    details: GroupDetailsFfi,
    groupIdHex: String,
    activeAccountId: String?,
): BulkLeavePreparation {
    val group = details.group
    return when {
        group.leaveBlocked -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN)
        group.leaveRequestPending -> BulkLeavePreparation.Pending
        group.pendingConfirmation -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.PENDING_INVITE)
        group.selfMembership.isNonMember() || group.disbanded || group.disbanding ->
            BulkLeavePreparation.Blocked(BulkLeaveBlockReason.ALREADY_LEFT)
        else -> prepareBulkLeaveFromRoster(details, groupIdHex, activeAccountId)
    }
}

private fun prepareBulkLeaveFromRoster(
    details: GroupDetailsFfi,
    groupIdHex: String,
    activeAccountId: String?,
): BulkLeavePreparation {
    val resolution = requireDepartureRoster(details, groupIdHex, activeAccountId)
    val applied = resolution.applied
    return when {
        GroupProjector.shouldDissolveAsSoleMember(applied.members, activeAccountId) ->
            BulkLeavePreparation.Blocked(BulkLeaveBlockReason.SOLE_MEMBER)
        GroupProjector.isSoleAdminWithOtherMembers(applied.group, activeAccountId, resolution.uniqueMemberCount) -> {
            val candidates =
                applied.members.filter { GroupProjector.canTransferAdminTo(applied.group, it, activeAccountId) }
            if (candidates.isEmpty()) {
                BulkLeavePreparation.Blocked(BulkLeaveBlockReason.SOLE_ADMIN)
            } else {
                BulkLeavePreparation.NeedsSuccessor(candidates)
            }
        }
        GroupProjector.canLeaveGroup(applied.group, activeAccountId, resolution.uniqueMemberCount) ->
            BulkLeavePreparation.Ready
        else -> BulkLeavePreparation.Blocked(BulkLeaveBlockReason.SOLE_ADMIN)
    }
}
