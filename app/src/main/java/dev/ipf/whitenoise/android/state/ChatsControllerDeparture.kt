package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Leave `groupIdHex` from the chat-list long-press menu. Mirrors the
 * conversation-screen guard: a sole admin in a multi-member group is
 * blocked (the group would lose its only admin); a sole admin in a
 * single-member group resets local protocol state without publishing a
 * leave that has no remaining participant. Both paths share `GroupProjector`'s
 * pure predicates so the safety levels stay aligned — see
 * [ConversationController.leaveGroup] for the canonical reference.
 *
 * Re-read the native durable row and full authoritative group details at the
 * commit boundary. A failed or inconsistent roster preserves local history.
 * Last-member removal uses native forget and the existing Android cleanup journal.
 */
internal suspend fun ChatsController.runChatListDeparture(
    groupIdHex: String,
    deleteAfterLeave: Boolean,
    onStage: (ChatDepartureStage) -> Unit,
): Boolean {
    val attempt =
        captureDepartureBinding()
            ?.let { binding ->
                ChatListDepartureAttempt(binding.account, groupIdHex, boundAccountIdHex(), binding.isCurrent, onStage)
            }?.takeIf { it.isCurrent() } ?: return false
    onStage(ChatDepartureStage.CHECKING)
    return runCatchingCancellable {
        val departed = departCapturedChat(attempt, deleteAfterLeave)
        if (!departed || !attempt.isCurrent()) {
            false
        } else {
            attempt.soleMemberResult ?: if (attempt.cleanupOnly && deleteAfterLeave) {
                completeDepartedChatCleanup(groupIdHex, onStage)
            } else {
                finishChatListDeparture(attempt, deleteAfterLeave)
            }
        }
    }.onFailure {
        if (attempt.isCurrent()) {
            appState.presentFailure(
                if (attempt.demoted) {
                    R.string.toast_demoted_but_couldnt_leave
                } else {
                    R.string.toast_couldnt_leave_chat
                },
                if (attempt.demoted) "CHAT_LEAVE_AFTER_DEMOTE" else "CHAT_LEAVE",
                it,
            )
        }
    }.getOrDefault(false)
}

/**
 * Hide the row optimistically and journal device cleanup. With [forgetProtocol] false, local history is
 * deleted and native membership is retained. Setting it true also retires the device's local protocol state.
 */
internal suspend fun ChatsController.runLocalChatListRemoval(
    groupIdHex: String,
    notify: Boolean,
    wording: LocalRemovalWording,
    observer: LocalChatDeleteObserver,
    forgetProtocol: Boolean,
    requireNativeEligibility: Boolean,
): Boolean =
    captureDepartureBinding()?.let { binding ->
        val account = binding.account
        val isCurrent = { binding.isCurrent() && appState.retainedAccountReactivationRef == null }
        if (!isCurrent()) return@let false
        var removedSnapshot: RemovedChatRowSnapshot? = null
        var nativeCommitted = false
        val wipe =
            runCatching {
                requireLocalDeleteEligibility(account, groupIdHex, requireNativeEligibility, isCurrent)
                appState.deleteChatGroupLocalWithRecovery(
                    LocalGroupRemovalRequest(account, groupIdHex, forgetProtocol),
                    isCurrent,
                    observer.readinessBudget,
                    onAdmitted = { removedSnapshot = removeChatRowOptimistically(groupIdHex) },
                ) {
                    nativeCommitted = true
                    if (isCurrent()) observer.onNativeCommitted()
                }
            }
        val failure = wipe.exceptionOrNull()
        if (failure != null) {
            appState.schedulePendingLocalGroupDeleteCleanup(retryTransport = true)
            if (isCurrent()) {
                if (nativeCommitted) {
                    removeChatRow(groupIdHex, removal = MembershipRemoval.LocalDeletion)
                    finishRemovedChatRowClientState(groupIdHex)
                } else {
                    removedSnapshot?.let(this::restoreRemovedChatRow)
                }
            }
            if (failure is CancellationException) throw failure
            if (isCurrent() && observer.presentsFailure) {
                // The retry keeps this removal's wording, so a retried abandonment never reads as a delete.
                appState.presentLocalDeleteFailure(
                    wording.failureTitle,
                    failure,
                    detail = AppText.Resource(wording.failureDetail),
                    notice =
                        appState.localDeleteRetryNotice(account, groupIdHex, isCurrent) {
                            deleteGroupLocalFromChatList(
                                groupIdHex,
                                wording = wording,
                                forgetProtocol = forgetProtocol,
                                requireNativeEligibility = requireNativeEligibility,
                            )
                        },
                )
            }
            if (isCurrent()) observer.onFailure(failure)
            false
        } else if (isCurrent()) {
            val success = wording.success.takeIf { notify }
            completeChatLocalRemoval(account, groupIdHex, wipe.getOrDefault(false), success, observer)
            true
        } else {
            false
        }
    } ?: false

/** A failed or inconsistent authoritative read is an error, never an inferred normal-member path. */
internal suspend fun ChatsController.prepareChatListDeparture(groupIdHex: String): List<AppGroupMemberRecordFfi> {
    val binding = captureDepartureBinding() ?: throw CancellationException("Account no longer active")
    val account = binding.account
    val activeId = boundAccountIdHex()
    val row = appState.marmotIo { chatListRow(account, groupIdHex) }
    binding.requireCurrent()
    check(row?.leaveRequestPending != true) { "Departure is awaiting native confirmation" }
    if (row?.selfMembership?.isNonMember() == true || row?.lifecycleState?.isRetired == true) return emptyList()
    val details = chatDepartureGroupDetails(account, groupIdHex)
    binding.requireCurrent()
    return if (details == null) {
        check(row == null) { "Native group changed during departure preparation" }
        emptyList()
    } else if (details.group.isRetired) {
        emptyList()
    } else {
        val resolution = requireDepartureRoster(details, groupIdHex, activeId)
        val applied = resolution.applied
        val handoverRequired =
            !GroupProjector.shouldDissolveAsSoleMember(applied.members, activeId) &&
                GroupProjector.isSoleAdminWithOtherMembers(
                    applied.group,
                    activeId,
                    resolution.uniqueMemberCount,
                )
        if (handoverRequired) {
            applied.members
                .filter { GroupProjector.canTransferAdminTo(applied.group, it, activeId) }
                .also { check(it.isNotEmpty()) { "No eligible administrator successor" } }
        } else {
            emptyList()
        }
    }
}

/** Grant only after revalidation; the ordinary departure path then reconciles roles, Leave and cleanup. */
internal suspend fun ChatsController.runChatListAdminHandover(
    groupIdHex: String,
    newAdmin: AppGroupMemberRecordFfi,
    onStage: (ChatDepartureStage) -> Unit,
): Boolean {
    val binding = captureDepartureBinding() ?: return false
    val account = binding.account
    val isCurrent = binding.isCurrent
    val grant =
        runCatchingCancellable {
            appState.withGroupCommitLock(account, groupIdHex) {
                if (!isCurrent()) return@withGroupCommitLock false
                val candidates = prepareChatListDeparture(groupIdHex)
                if (!isCurrent()) return@withGroupCommitLock false
                // A remote handover may already have removed the need to grant; never replay it blindly.
                if (candidates.isNotEmpty()) {
                    check(candidates.any { it.memberIdHex.equals(newAdmin.memberIdHex, ignoreCase = true) }) {
                        "Administrator successor changed"
                    }
                    val promoted =
                        appState.runGroupChange(
                            account,
                            groupIdHex,
                            stillWanted = isCurrent,
                            actionLabel = R.string.group_action_transfer_and_leave,
                            affectedMemberIds = listOf(newAdmin.memberIdHex),
                        ) {
                            appState.marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                                promoteAdminDetailed(account, groupIdHex, newAdmin.memberIdHex)
                            }
                        }
                    if (isCurrent()) {
                        onStage(ChatDepartureStage.ADMIN_GRANTED)
                        appState.attachedChatList.applyLocalGroupUpdate(promoted.details.group)
                    }
                }
                true
            }
        }.onFailure {
            if (isCurrent()) {
                appState.presentFailure(R.string.toast_couldnt_update_admin, "CHAT_DELETE_ADMIN_TRANSFER", it)
            }
        }.getOrDefault(false)
    return grant &&
        isCurrent() &&
        leaveAndDeleteFromChatList(groupIdHex) { stage ->
            if (stage != ChatDepartureStage.CHECKING) onStage(stage)
        }
}

/** Resolve membership under the native commit lock before selecting a departure branch. */
internal suspend fun ChatsController.departCapturedChat(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
): Boolean =
    appState.withGroupCommitLock(attempt.account, attempt.groupId) {
        if (!attempt.isCurrent()) return@withGroupCommitLock false
        val row = appState.marmotIo { chatListRow(attempt.account, attempt.groupId) }
        if (!attempt.isCurrent()) return@withGroupCommitLock false
        when {
            row == null -> departWithoutChatRow(attempt, deleteAfterLeave)
            row.leaveRequestPending -> {
                foldChatRow(row)
                appState.presentTransient(
                    R.string.toast_leave_not_confirmed_history_kept,
                    kind = TransientNoticeKind.Information,
                )
                false
            }
            row.selfMembership.isNonMember() -> {
                foldChatRow(row)
                attempt.cleanupOnly = true
                attempt.onStage(ChatDepartureStage.LEFT)
                true
            }
            row.lifecycleState.isRetired -> {
                foldChatRow(row)
                if (deleteAfterLeave) {
                    attempt.cleanupOnly = true
                    attempt.onStage(ChatDepartureStage.LEFT)
                }
                deleteAfterLeave
            }
            else -> departJoinedChat(attempt, deleteAfterLeave)
        }
    }

/** A wiped app projection does not prove that the native MLS group has been left. */
internal suspend fun ChatsController.departWithoutChatRow(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
): Boolean {
    val details = chatDepartureGroupDetails(attempt.account, attempt.groupId)
    if (!attempt.isCurrent()) return false
    return if (details == null) {
        attempt.cleanupOnly = true
        true
    } else {
        departJoinedChat(attempt, deleteAfterLeave, details)
    }
}

/** Only an exact native UnknownGroup proves absence; transport and hydration failures preserve history. */
internal suspend fun ChatsController.chatDepartureGroupDetails(
    account: String,
    groupIdHex: String,
): GroupDetailsFfi? =
    try {
        appState.marmotIo { groupDetails(account, groupIdHex) }
    } catch (failure: MarmotKitException.UnknownGroup) {
        if (!failure.groupIdHex.equals(groupIdHex, ignoreCase = true)) throw failure
        null
    }

/** Read roles at the commit boundary; Android never invents a roster after a failed native read. */
internal suspend fun ChatsController.departJoinedChat(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
    preparedDetails: GroupDetailsFfi? = null,
): Boolean {
    val details = preparedDetails ?: appState.marmotIo { groupDetails(attempt.account, attempt.groupId) }
    if (!attempt.isCurrent()) return false
    val resolution = requireDepartureRoster(details, attempt.groupId, attempt.activeAccountId)
    return departResolvedChat(attempt, deleteAfterLeave, resolution)
}

/**
 * Leaves a chat whose authoritative roster [resolution] has been read. A durable leave request already pending
 * stays provisional, so it keeps the history and reports that the leave is not confirmed yet.
 */
internal suspend fun ChatsController.departResolvedChat(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
    resolution: GroupRosterResolution,
): Boolean {
    val group = resolution.applied.group
    attempt.members = resolution.applied.members
    val count = resolution.uniqueMemberCount
    val sole = GroupProjector.shouldDissolveAsSoleMember(attempt.members, attempt.activeAccountId)
    return when {
        group.leaveRequestPending -> {
            appState.presentTransient(
                R.string.toast_leave_not_confirmed_history_kept,
                kind = TransientNoticeKind.Information,
            )
            false
        }
        group.isRetired -> {
            if (deleteAfterLeave) {
                attempt.cleanupOnly = true
                attempt.onStage(ChatDepartureStage.LEFT)
            }
            deleteAfterLeave
        }
        !chatListDepartureAllowed(group, attempt.activeAccountId, count, sole) -> false
        sole -> {
            removeSoleMemberChat(attempt, deleteAfterLeave)
            true
        }
        GroupProjector.isAdminRef(group, attempt.activeAccountId) ->
            appState.leaveAsAdmin(attempt.account, attempt.groupId) { demoteAndLeaveChat(attempt) }
        else -> appState.leaveWithAdmission(attempt.account, attempt.groupId)
    }
}

/**
 * Steps down as admin, asking first if MDK holds that back, then leaves, even if the chat list goes away. The
 * question stays cancellable, so a departure cancelled while the user decides changes nothing; once the step-down
 * starts, it and the leave after it run to completion together.
 */
internal suspend fun ChatsController.demoteAndLeaveChat(attempt: ChatListDepartureAttempt): SendSummaryFfi =
    appState.runGroupChange(
        attempt.account,
        attempt.groupId,
        actionLabel = R.string.group_action_step_down_and_leave,
    ) {
        withContext(NonCancellable) {
            val demotion =
                appState.marmotIo(MarmotTraceSection.SELF_DEMOTE_ADMIN) {
                    selfDemoteAdminDetailed(attempt.account, attempt.groupId)
                }
            attempt.demoted = true
            if (attempt.isCurrent()) {
                attempt.onStage(ChatDepartureStage.ADMIN_DEMOTED)
                appState.attachedChatList.applyLocalGroupUpdate(demotion.details.group)
            }
            appState.marmotIo { leaveGroup(attempt.account, attempt.groupId) }
        }
    }

internal fun ChatsController.chatListDepartureAllowed(
    group: AppGroupRecordFfi,
    activeAccountIdHex: String?,
    memberCount: Int,
    soleMember: Boolean,
): Boolean {
    val allowed = soleMember || GroupProjector.canLeaveGroup(group, activeAccountIdHex, memberCount)
    if (!allowed) {
        appState.present(R.string.toast_make_another_admin_before_leaving, R.string.toast_group_needs_admin)
    }
    return allowed
}

internal suspend fun ChatsController.removeSoleMemberChat(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
) {
    if (!deleteAfterLeave) {
        appState.deleteGroupLocalWithClientCleanup(attempt.account, attempt.groupId)
        return
    }
    // Forget retires native MLS state. The existing durable platform journal makes trailing cleanup recoverable.
    var deferred = false
    val deleted =
        deleteGroupLocalFromChatList(
            attempt.groupId,
            notify = false,
            forgetProtocol = true,
            observer =
                LocalChatDeleteObserver(
                    onNativeCommitted = { attempt.onStage(ChatDepartureStage.CLEANUP_PENDING) },
                    onCleanupDeferred = { deferred = true },
                ),
        )
    attempt.soleMemberResult = deleted && !deferred
    if (attempt.soleMemberResult == true) attempt.onStage(ChatDepartureStage.COMPLETED)
}

/** Match the durable native group and reject a partial or inconsistent roster before a departure decision. */
internal fun requireDepartureRoster(
    details: GroupDetailsFfi,
    groupIdHex: String,
    activeAccountId: String?,
): GroupRosterResolution {
    val resolution = resolveAuthoritativeGroupRoster(details, activeAccountId)
    check(details.group.groupIdHex.equals(groupIdHex, ignoreCase = true) && resolution.invariant == null) {
        "Authoritative group roster unavailable"
    }
    return resolution
}

/** The binding captured before the first read or mutation of a departure. */
internal class DepartureBinding(
    val account: String,
    val isCurrent: () -> Boolean,
) {
    fun requireCurrent() {
        if (!isCurrent()) throw CancellationException("Account replaced")
    }
}

internal fun ChatsController.captureDepartureBinding(): DepartureBinding? {
    val account = accountRef ?: return null
    val epoch = bindEpoch
    val runtime = appState.runtimeGeneration
    return DepartureBinding(account) {
        accountRef == account && isActiveBindEpoch(epoch) && departureSessionAvailable(account, runtime)
    }
}

internal fun ChatsController.departureSessionAvailable(
    account: String,
    runtime: Int,
): Boolean {
    val ownsAccount = appState.activeAccountRef == account && appState.runtimeGeneration == runtime
    return ownsAccount && !appState.signOutInProgress && !appState.wipeInProgress
}

/** Confirm native departure before admitting cleanup; uncertainty always retains history. */
internal suspend fun ChatsController.finishChatListDeparture(
    attempt: ChatListDepartureAttempt,
    deleteAfterLeave: Boolean,
): Boolean {
    val confirmed =
        !deleteAfterLeave || confirmChatListDeparture(attempt.account, attempt.groupId, attempt.isCurrent)
    if (!confirmed) return false
    attempt.onStage(ChatDepartureStage.LEFT)
    recordChatListDeparture(attempt.account, attempt.groupId, attempt.activeAccountId, attempt.members)
    return if (deleteAfterLeave) {
        completeDepartedChatCleanup(attempt.groupId, attempt.onStage)
    } else {
        appState.presentTransient(R.string.toast_left_chat)
        attempt.onStage(ChatDepartureStage.COMPLETED)
        true
    }
}

/** Native commit and trailing Android cleanup are distinct; deferred cleanup is not full completion. */
internal suspend fun ChatsController.completeDepartedChatCleanup(
    groupIdHex: String,
    onStage: (ChatDepartureStage) -> Unit,
): Boolean {
    onStage(ChatDepartureStage.CLEANUP_PENDING)
    var deferred = false
    val deleted =
        deleteGroupLocalFromChatList(
            groupIdHex,
            wording = LocalRemovalWording.Delete.copy(failureTitle = R.string.toast_left_chat_delete_failed),
            observer = LocalChatDeleteObserver(onCleanupDeferred = { deferred = true }),
        )
    return (deleted && !deferred).also { if (it) onStage(ChatDepartureStage.COMPLETED) }
}

/** A durable leave request remains provisional even after MDK projects LEFT. */
internal suspend fun ChatsController.confirmChatListDeparture(
    account: String,
    groupIdHex: String,
    isCurrent: () -> Boolean,
): Boolean {
    // An evicted MLS session can reject roster reads; use the durable native row.
    val departureRow =
        runCatchingCancellable {
            appState.marmotIo { chatListRow(account, groupIdHex) }
        }.getOrNull()
    if (!isCurrent()) return false
    departureRow?.let { foldChatRow(it) }
    val confirmed =
        departureRow != null &&
            !departureRow.leaveRequestPending &&
            (departureRow.selfMembership.isNonMember() || departureRow.lifecycleState.isRetired)
    if (!confirmed) {
        appState.presentTransient(
            R.string.toast_leave_not_confirmed_history_kept,
            kind = TransientNoticeKind.Information,
        )
    }
    return confirmed
}

/** Retire presentation snapshots only after the native departure settles on the current bind. */
internal fun ChatsController.recordChatListDeparture(
    account: String,
    groupIdHex: String,
    activeAccountIdHex: String?,
    members: List<AppGroupMemberRecordFfi>,
) {
    appState.removeComposerExpansionForGroup(account, groupIdHex)
    // A removed device's account stays in the group through its other device, so its roster keeps the account.
    val accountStaysOnRoster =
        chatRowsByGroup[chatRowKey(groupIdHex)]?.selfMembership == SelfMembershipFfi.DEVICE_REMOVED
    if (!accountStaysOnRoster) appState.removeActiveAccountFromGroupMemberSnapshot(account, groupIdHex)
    if (activeAccountIdHex != null) {
        val departedMembers =
            if (accountStaysOnRoster) {
                members
            } else {
                GroupProjector.membersWithoutActiveAccount(members, activeAccountIdHex)
            }
        memberCacheByGroup = memberCacheByGroup + (groupIdHex to departedMembers)
        removedGroupIds = removedGroupIds + groupIdHex
        recompute()
    }
}

/** Recheck the captured native capability before the row can be hidden or local deletion admitted. */
internal suspend fun ChatsController.requireLocalDeleteEligibility(
    account: String,
    groupIdHex: String,
    required: Boolean,
    isCurrent: () -> Boolean,
) {
    if (!required) return
    val row =
        kotlinx.coroutines.withTimeoutOrNull(CHAT_LIST_BATCH_STEP_TIMEOUT_MS) {
            liveSubscriptions.presentedRowByGroup?.invoke(account, groupIdHex)
        }
    if (!isCurrent()) throw CancellationException("Account replaced")
    check(
        row != null &&
            row.row.groupIdHex.equals(groupIdHex, ignoreCase = true) &&
            row.actions.canDeleteLocal,
    ) { "Native local deletion is unavailable" }
}

/** Settles a committed removal, confirming it with [success] only once its Android cleanup also finished. */
internal fun ChatsController.completeChatLocalRemoval(
    account: String,
    groupIdHex: String,
    cleanupComplete: Boolean,
    @StringRes success: Int?,
    observer: LocalChatDeleteObserver,
) {
    appState.dismissLocalDeleteFailure(account, groupIdHex)
    removeChatRow(groupIdHex, removal = MembershipRemoval.LocalDeletion)
    finishRemovedChatRowClientState(groupIdHex)
    if (!cleanupComplete) observer.onCleanupDeferred()
    if (success != null && cleanupComplete) appState.presentTransient(success)
}

/**
 * Flip the chat-list row for [groupIdHex] to its left state after a leave
 * initiated from another surface (the conversation Details screen), where
 * the engine pushes no chat-list update for a self-leave so the row would
 * otherwise stay active until the next bind (issue #767).
 *
 * Mirrors the row-state updates the chat-list [leaveGroup] makes itself:
 * fold the group into [removedGroupIds] (the authoritative removal marker
 * [ChatListItem.removedFromGroup] honours regardless of the cached roster)
 * and, when a roster is already cached, drop self from it so the snapshot
 * agrees, then [recompute] so the row re-projects immediately. No-op when
 * no account is bound or the group isn't on this controller's chat list.
 */
internal fun ChatsController.markGroupLeft(groupIdHex: String) {
    if (accountRef == null) return
    if (chatRows.none { it.groupIdHex == groupIdHex }) return
    val activeAccountIdHex = appState.activeAccount?.accountIdHex
    memberCacheByGroup[groupIdHex]?.let { cached ->
        if (activeAccountIdHex != null) {
            memberCacheByGroup =
                memberCacheByGroup +
                (groupIdHex to GroupProjector.membersWithoutActiveAccount(cached, activeAccountIdHex))
        }
    }
    removedGroupIds = removedGroupIds + groupIdHex
    recompute()
}
