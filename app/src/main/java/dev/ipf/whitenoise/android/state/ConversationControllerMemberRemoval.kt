package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException

private const val REMOVE_OPERATION = "GROUP_REMOVE_MEMBER"

/** Removes [member] after its reviewed change reaches the app-owned roster queue. */
suspend fun ConversationController.removeMember(
    member: AppGroupMemberRecordFfi,
    refreshAuthorityBeforeCommit: Boolean = false,
    onStillSending: () -> Unit = {},
): Boolean {
    val owner = rosterAdmissionOwner(R.string.toast_couldnt_remove_member) ?: return false
    if (isMemberMutationPending(member.memberIdHex)) return false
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

/** Scopes failure feedback for a profile-sheet removal to the active sheet visit instead of the open chat route. */
internal class ProfileRemovalFeedback(
    val isVisitActive: () -> Boolean,
    val onFailure: (ToastMessage) -> Unit,
    val onStillSending: () -> Unit = {},
)

/**
 * Removes [memberIdHex] after an already-admitted profile confirmation, revalidating authority under the group lock
 * even if the user switches accounts while the fresh management read is in flight.
 */
internal suspend fun ConversationController.removeProfileMember(
    owner: GroupRosterQueueOwner,
    memberIdHex: String,
    @StringRes unavailableDetail: Int,
    @StringRes rosterChangedDetail: Int,
    profileFeedback: ProfileRemovalFeedback? = null,
): Boolean {
    if (isMemberMutationPending(memberIdHex)) return false
    val target = OptimisticGroupRosterMutation.Remove(memberIdHex)
    val onStillSending = profileFeedback?.onStillSending ?: {}
    return submitRosterChange(owner, target, onStillSending = onStillSending) { turn, refreshAuthority ->
        val changes = turn.mutations.filterIsInstance<OptimisticGroupRosterMutation.Remove>()
        optimisticGroupRosterMutation.track(changes.first()) {
            removeQueuedMembers(
                owner = owner,
                changes = changes,
                refreshAuthorityBeforeCommit = true,
                refreshAuthority = refreshAuthority,
                unavailableDetail = unavailableDetail,
                rosterChangedDetail = rosterChangedDetail,
                profileFeedback = profileFeedback,
            )
        }
    }
}

/** Submits consecutive reviewed removals in one native call and settles each target independently. */
@Suppress("LongParameterList")
private suspend fun ConversationController.removeQueuedMembers(
    owner: GroupRosterQueueOwner,
    changes: List<OptimisticGroupRosterMutation.Remove>,
    refreshAuthorityBeforeCommit: Boolean,
    refreshAuthority: Boolean,
    @StringRes unavailableDetail: Int? = null,
    @StringRes rosterChangedDetail: Int? = null,
    profileFeedback: ProfileRemovalFeedback? = null,
): GroupRosterChangeResult =
    appState.withMemberChangeLock(owner.accountRef, owner.groupIdHex) {
        val targets = changes.map(OptimisticGroupRosterMutation.Remove::memberIdHex)
        if (!maySendRosterChange(owner)) return@withMemberChangeLock rejectedRemovals(targets)
        var attempted = emptyList<String>()
        var accepted = false
        try {
            runCatchingCancellable {
                withStartingRosterAuthority(owner, refreshAuthorityBeforeCommit || refreshAuthority) {
                    val selected =
                        targets
                            .distinctBy(String::lowercase)
                            .filter {
                                !it.equals(conversationAccountIdHex, ignoreCase = true) &&
                                    authoritativeAdministrationTarget(it) != null
                            }
                    if (selected.isEmpty()) return@withStartingRosterAuthority rejectedRemovals(targets)
                    val result =
                        invokeQueuedRemovals(this@removeQueuedMembers, owner, selected) { attempted = selected }
                    accepted = result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                    if (!maySendRosterChange(owner)) return@withStartingRosterAuthority rejectedRemovals(targets)
                    settleKeptRosterChange(owner, result, submittedRemovals(targets, attempted))
                        ?.let { return@withStartingRosterAuthority it }
                    if (applyConfirmedRemovals(owner, result)) {
                        removalOutcomes(targets, attempted)
                    } else {
                        this@removeQueuedMembers.reconcileRemovals(owner, targets, attempted)
                    }
                }?.also { result ->
                    // A removal MDK accepted did not fail when only a teardown kept its roster from being read.
                    val made = accepted && !maySendRosterChange(owner)
                    if (!made && result.failed) {
                        presentRemovalFailure(
                            owner = owner,
                            authorityUncertain = result.authorityUncertain && result.stillSending.none { it },
                            rosterChangedDetail = rosterChangedDetail,
                            profileFeedback = profileFeedback,
                        )
                    }
                } ?: rejectedRemovals(targets, authorityUncertain = true).also {
                    presentRemovalFailure(
                        owner = owner,
                        authorityUncertain = false,
                        unread = true,
                        unavailableDetail = unavailableDetail,
                        profileFeedback = profileFeedback,
                    )
                }
            }.getOrElse { failure ->
                handleRemovalFailure(owner, targets, attempted, failure, rosterChangedDetail, profileFeedback)
            }
        } catch (declined: GroupChangeDeclinedException) {
            reportUnconsentedRosterChange(owner, R.string.toast_couldnt_remove_member, declined)
            rejectedRemovals(targets)
        }
    }

/** Applies the returned details before deciding whether a separate roster read is necessary. */
private fun ConversationController.applyConfirmedRemovals(
    owner: GroupRosterQueueOwner,
    result: GroupMutationResultFfi,
): Boolean =
    applyMutationDetails(owner.accountRef, result.details) &&
        result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN

/** Distinguishes stale authority from an ambiguous native completion. */
@Suppress("LongParameterList")
private suspend fun ConversationController.handleRemovalFailure(
    owner: GroupRosterQueueOwner,
    targets: List<String>,
    attempted: List<String>,
    failure: Throwable,
    @StringRes rosterChangedDetail: Int? = null,
    profileFeedback: ProfileRemovalFeedback? = null,
): GroupRosterChangeResult =
    when (failure) {
        is QueuedRosterChangedException -> {
            presentRemovalFailure(
                owner = owner,
                authorityUncertain = false,
                unread = failure.unread,
                rosterChangedDetail = rosterChangedDetail,
                profileFeedback = profileFeedback,
            )
            rejectedRemovals(targets, authorityUncertain = true)
        }
        else -> reconcileRemovalFailure(owner, targets, attempted, failure, profileFeedback)
    }

/** Pins the reviewed cohort through native handoff and any consent retry. */
private suspend fun ConversationController.invokeQueuedRemovals(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    selected: List<String>,
    onInvoked: () -> Unit,
): GroupMutationResultFfi {
    val mayAsk = origin.rosterQuestionCheck(owner)
    return appState.runGroupChange(
        owner.accountRef,
        owner.groupIdHex,
        stillWanted = mayAsk,
        actionLabel = R.string.remove_member,
        affectedMemberIds = selected,
        recheckBeforeAcknowledgement = {
            origin.recheckQueuedRosterConsent(owner, mayAsk) {
                selected.all { authoritativeAdministrationTarget(it) != null }
            }
        },
    ) {
        appState.marmotIo(MarmotTraceSection.REMOVE_MEMBERS) {
            if (!isAdmittedGroupChange() && (this !== conversationMarmot || !origin.mayStartRosterChange(owner))) {
                throw CancellationException("Group roster owner changed")
            }
            onInvoked()
            removeMembersDetailed(owner.accountRef, owner.groupIdHex, selected)
        }
    }
}

/** Read back a possible partial removal before reporting failure to the user. */
@Suppress("LongParameterList")
private suspend fun ConversationController.reconcileRemovalFailure(
    owner: GroupRosterQueueOwner,
    targets: List<String>,
    attempted: List<String>,
    failure: Throwable,
    profileFeedback: ProfileRemovalFeedback? = null,
): GroupRosterChangeResult {
    val result = reconcileRemovals(owner, targets, attempted)
    val gone = targets.filterIndexed { index, _ -> result.confirmed[index] }
    if (groupChangeTaken(failure, shown = attempted.isNotEmpty() && gone.containsAll(attempted))) {
        val kept = stillSendingRosterChange(owner, submittedRemovals(targets, attempted))
        if (kept.failed) {
            presentRemovalFailure(
                owner,
                authorityUncertain = false,
                rosterChangedDetail = R.string.toast_group_roster_changed,
                profileFeedback = profileFeedback,
            )
        }
        return kept
    }
    if (result.confirmed.all { it }) return result
    reportRosterFailure(owner, R.string.toast_couldnt_remove_member, profileFeedback?.isVisitActive) {
        val detail =
            if (result.authorityUncertain) R.string.toast_group_member_change_unconfirmed else R.string.error_try_again
        if (profileFeedback != null) {
            profileFeedback.onFailure(
                ToastMessage(AppText.Resource(R.string.toast_couldnt_remove_member), AppText.Resource(detail)),
            )
        } else {
            recordMutationFailure(
                title = R.string.toast_couldnt_remove_member,
                operationCode = REMOVE_OPERATION,
                throwable = failure,
                detail = AppText.Resource(detail),
            )
        }
    }
    return result
}

/** Reports whether the current administrator must retry or wait for confirmed membership. */
@Suppress("LongParameterList")
private fun ConversationController.presentRemovalFailure(
    owner: GroupRosterQueueOwner,
    authorityUncertain: Boolean,
    unread: Boolean = false,
    @StringRes unavailableDetail: Int? = null,
    @StringRes rosterChangedDetail: Int? = null,
    profileFeedback: ProfileRemovalFeedback? = null,
) = reportRosterFailure(owner, R.string.toast_couldnt_remove_member, profileFeedback?.isVisitActive) {
    if (profileFeedback != null) {
        val detail =
            when {
                unavailableDetail != null -> unavailableDetail
                authorityUncertain -> R.string.toast_group_member_change_unconfirmed
                unread -> R.string.error_try_again
                else -> checkNotNull(rosterChangedDetail)
            }
        profileFeedback.onFailure(
            ToastMessage(AppText.Resource(R.string.toast_couldnt_remove_member), AppText.Resource(detail)),
        )
    } else {
        when {
            unavailableDetail != null -> appState.present(R.string.toast_couldnt_remove_member, unavailableDetail)
            authorityUncertain ->
                presentUnconfirmedRosterChange(R.string.toast_couldnt_remove_member, REMOVE_OPERATION)
            unread -> presentRosterRefusal(R.string.toast_couldnt_remove_member, REMOVE_OPERATION, unread = true)
            rosterChangedDetail != null -> appState.present(R.string.toast_couldnt_remove_member, rosterChangedDetail)
            else -> presentRosterChanged(R.string.toast_couldnt_remove_member)
        }
    }
}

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
        targets.map { ref ->
            attempted.any { it.equals(ref, ignoreCase = true) } &&
                members.none { it.memberIdHex.equals(ref, ignoreCase = true) }
        },
    )

/** Maps the submitted subset back to each original ticket, including members who left before dispatch. */
private fun submittedRemovals(
    targets: List<String>,
    attempted: List<String>,
): List<Boolean> = targets.map { ref -> attempted.any { it.equals(ref, ignoreCase = true) } }
