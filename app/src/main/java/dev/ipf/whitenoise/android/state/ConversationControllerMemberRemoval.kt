package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException

private const val REMOVE_OPERATION = "GROUP_REMOVE_MEMBER"

/**
 * Removes [member] after its reviewed change reaches the app-owned roster queue. Returns whether that is done, and
 * calls [onStillSending] first when it is not because MDK keeps the change and publishes it later.
 */
suspend fun ConversationController.removeMember(
    member: AppGroupMemberRecordFfi,
    refreshAuthorityBeforeCommit: Boolean = false,
    onStillSending: () -> Unit = {},
): Boolean {
    val owner = rosterAdmissionOwner(R.string.toast_couldnt_remove_member) ?: return false
    val target = OptimisticGroupRosterMutation.Remove(member.memberIdHex)
    val confirmed =
        submitRosterChange(owner, target, onStillSending = onStillSending) { turn, refreshAuthority ->
            val changes = turn.mutations.filterIsInstance<OptimisticGroupRosterMutation.Remove>()
            optimisticGroupRosterMutation.track(changes.first()) {
                removeQueuedMembers(
                    owner,
                    changes,
                    refreshAuthorityBeforeCommit,
                    refreshAuthority,
                )
            }
        }
    if (confirmed && ownsRosterChange(owner)) presentConversationTransient(R.string.toast_member_removed)
    return confirmed
}

/** Submits consecutive reviewed removals in one native call and settles each target independently. */
private suspend fun ConversationController.removeQueuedMembers(
    owner: GroupRosterQueueOwner,
    changes: List<OptimisticGroupRosterMutation.Remove>,
    refreshAuthorityBeforeCommit: Boolean,
    refreshAuthority: Boolean,
): GroupRosterChangeResult =
    appState.withGroupCommitLock(owner.accountRef, owner.groupIdHex) {
        val targets = changes.map(OptimisticGroupRosterMutation.Remove::memberIdHex)
        if (!ownsRosterChange(owner)) return@withGroupCommitLock rejectedRemovals(targets)
        var attempted = emptyList<String>()
        try {
            runCatchingCancellable {
                withRosterChangeAuthority(owner, refreshAuthorityBeforeCommit || refreshAuthority, null) {
                    val selected =
                        targets.distinctBy(String::lowercase).filter { authoritativeAdministrationTarget(it) != null }
                    if (selected.isEmpty()) return@withRosterChangeAuthority rejectedRemovals(targets)
                    val result =
                        invokeQueuedRemovals(this@removeQueuedMembers, owner, selected) { attempted = selected }
                    settleKeptRosterChange(owner, result, submittedRemovals(targets, attempted))
                        ?.let { return@withRosterChangeAuthority it }
                    if (!ownsRosterChange(owner)) return@withRosterChangeAuthority rejectedRemovals(targets)
                    if (applyMutationDetails(owner.accountRef, result.details)) {
                        removalOutcomes(targets, attempted)
                    } else {
                        this@removeQueuedMembers.reconcileRemovals(owner, targets, attempted)
                    }
                }?.also { result ->
                    if (ownsRosterChange(owner)) presentRemovalFailure(result)
                } ?: rejectedRemovals(targets, authorityUncertain = true).also {
                    if (ownsRosterChange(owner)) {
                        presentRosterRefusal(R.string.toast_couldnt_remove_member, REMOVE_OPERATION, unread = true)
                    }
                }
            }.getOrElse { failure -> handleRemovalFailure(owner, targets, attempted, failure) }
        } catch (_: GroupChangeDeclinedException) {
            rejectedRemovals(targets)
        }
    }

/** Distinguishes stale authority from an ambiguous native completion. */
private suspend fun ConversationController.handleRemovalFailure(
    owner: GroupRosterQueueOwner,
    targets: List<String>,
    attempted: List<String>,
    failure: Throwable,
): GroupRosterChangeResult =
    when (failure) {
        is QueuedRosterChangedException -> {
            if (ownsRosterChange(owner)) {
                presentRosterRefusal(R.string.toast_couldnt_remove_member, REMOVE_OPERATION, failure.unread)
            }
            rejectedRemovals(targets, authorityUncertain = true)
        }
        else -> reconcileRemovalFailure(owner, targets, attempted, failure)
    }

/** Pins the reviewed cohort through native handoff and any consent retry. */
private suspend fun ConversationController.invokeQueuedRemovals(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    selected: List<String>,
    onInvoked: () -> Unit,
): GroupMutationResultFfi =
    appState.runGroupChange(
        owner.accountRef,
        owner.groupIdHex,
        stillWanted = { origin.ownsRosterChange(owner) },
        actionLabel = R.string.remove_member,
        affectedMemberIds = selected,
        recheckBeforeAcknowledgement = {
            origin.recheckQueuedRosterConsent(owner) {
                selected.all { authoritativeAdministrationTarget(it) != null }
            }
        },
    ) {
        appState.marmotIo(MarmotTraceSection.REMOVE_MEMBERS) {
            if (!isAdmittedGroupChange() && (this !== conversationMarmot || !origin.ownsRosterChange(owner))) {
                throw CancellationException("Group roster owner changed")
            }
            onInvoked()
            removeMembersDetailed(owner.accountRef, owner.groupIdHex, selected)
        }
    }

/** Read back a possible partial removal before reporting failure under the initiating owner. */
private suspend fun ConversationController.reconcileRemovalFailure(
    owner: GroupRosterQueueOwner,
    targets: List<String>,
    attempted: List<String>,
    failure: Throwable,
): GroupRosterChangeResult {
    val result = reconcileRemovals(owner, targets, attempted)
    val gone = targets.filterIndexed { index, _ -> result.confirmed[index] }
    if (groupChangeStillSending(failure, shown = attempted.isNotEmpty() && gone.containsAll(attempted))) {
        return stillSendingRosterChange(owner, submittedRemovals(targets, attempted)).also {
            if (ownsRosterChange(owner)) presentRemovalFailure(it)
        }
    }
    if (result.failed && ownsRosterChange(owner)) {
        val detail =
            if (result.authorityUncertain) R.string.toast_group_member_change_unconfirmed else R.string.error_try_again
        recordMutationFailure(
            title = R.string.toast_couldnt_remove_member,
            operationCode = REMOVE_OPERATION,
            throwable = failure,
            detail = AppText.Resource(detail),
        )
    }
    return result
}

/**
 * Reports whether the current administrator must retry or wait for confirmed membership. Someone whose removal was not
 * sent with the ones that MDK keeps was no longer there to be removed, so for them the group has changed.
 */
private fun ConversationController.presentRemovalFailure(result: GroupRosterChangeResult) {
    if (!result.failed) return
    if (result.authorityUncertain && result.stillSending.none { it }) {
        presentUnconfirmedRosterChange(R.string.toast_couldnt_remove_member, REMOVE_OPERATION)
    } else {
        presentRosterChanged(R.string.toast_couldnt_remove_member)
    }
}

/** Says for each confirmed removal whether it was among those handed to MDK. */
private fun submittedRemovals(
    targets: List<String>,
    attempted: List<String>,
): List<Boolean> = targets.map { ref -> attempted.any { it.equals(ref, ignoreCase = true) } }

/** Preserves one result per original confirmation when the batch cannot proceed. */
private fun rejectedRemovals(
    targets: List<String>,
    authorityUncertain: Boolean = false,
): GroupRosterChangeResult = GroupRosterChangeResult(targets.map { false }, authorityUncertain)

/** Checks the latest authority only when the original batch might have reached native. */
private suspend fun ConversationController.reconcileRemovals(
    owner: GroupRosterQueueOwner,
    targets: List<String>,
    attempted: List<String>,
): GroupRosterChangeResult =
    if (attempted.isEmpty()) {
        rejectedRemovals(targets)
    } else {
        withRosterChangeAuthority(owner, true, rejectedRemovals(targets, authorityUncertain = true)) {
            removalOutcomes(targets, attempted)
        }
    }

/** Confirms only handed-off targets whose absence is now visible in the authoritative roster. */
private fun ConversationController.removalOutcomes(
    targets: List<String>,
    attempted: List<String>,
): GroupRosterChangeResult =
    GroupRosterChangeResult(
        targets.zip(submittedRemovals(targets, attempted)) { ref, submitted ->
            submitted && members.none { it.memberIdHex.equals(ref, ignoreCase = true) }
        },
    )
