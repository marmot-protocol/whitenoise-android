package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Extracts [RetiredChatTargetChangedException] from direct or [LocalGroupDeleteFailure]-wrapped failures. */
internal fun Throwable.retiredChatTargetChanged(): RetiredChatTargetChangedException? =
    when (this) {
        is RetiredChatTargetChangedException -> this
        is LocalGroupDeleteFailure -> cause as? RetiredChatTargetChangedException
        else -> null
    }

/** Whether [row] still identifies the exact requested group id as a retired predecessor or confirmed non-member. */
internal fun ChatListRowFfi.isStillRetiredPredecessor(requestedGroupIdHex: String): Boolean =
    groupIdHex.equals(requestedGroupIdHex, ignoreCase = true) &&
        !leaveRequestPending &&
        (lifecycleState.isRetired || selfMembership.isNonMember())

/** Whether [group] still identifies the exact requested group id as a retired predecessor or confirmed non-member. */
internal fun AppGroupRecordFfi.isStillRetiredPredecessor(requestedGroupIdHex: String): Boolean =
    groupIdHex.equals(requestedGroupIdHex, ignoreCase = true) &&
        !leaveRequestPending &&
        (isRetired || selfMembership.isNonMember())

/**
 * Verifies at commit time that [groupIdHex] still refers to the retired predecessor rather than a stitched
 * successor. Throws [RetiredChatTargetChangedException] with the fresh row/group when the target changed.
 */
internal suspend fun WhiteNoiseAppState.requireRetiredPredecessorAtCommit(
    account: String,
    groupIdHex: String,
) {
    val row = marmotIo { chatListRow(account, groupIdHex) }
    if (row != null && !row.isStillRetiredPredecessor(groupIdHex)) {
        throw RetiredChatTargetChangedException(row = row)
    }
    // A reinitialized row or missing projection can already resolve to a stitched successor on groupDetails.
    if (row == null || row.lifecycleState == GroupLifecycleStateFfi.REINITIALIZED) {
        val details = readRetiredPredecessorDetails(account, groupIdHex)
        if (details != null && !details.group.isStillRetiredPredecessor(groupIdHex)) {
            throw RetiredChatTargetChangedException(row = row, group = details.group)
        }
    }
}

private suspend fun WhiteNoiseAppState.readRetiredPredecessorDetails(
    account: String,
    groupIdHex: String,
): GroupDetailsFfi? =
    try {
        marmotIo { groupDetails(account, groupIdHex) }
    } catch (missing: MarmotKitException.UnknownGroup) {
        if (!missing.groupIdHex.equals(groupIdHex, ignoreCase = true)) throw missing
        null
    }

/** Stages cleanup and commits native removal, discarding a newly staged journal if the retired target changed. */
internal suspend fun WhiteNoiseAppState.stageAndDeleteGroupForRequest(
    request: LocalGroupRemovalRequest,
    attempt: LocalGroupDeleteAttempt,
    present: suspend () -> Boolean,
    prepare: suspend () -> PendingLocalGroupDeleteCleanup,
): PendingLocalGroupDeleteCleanup? {
    val account = request.account
    val groupIdHex = request.groupIdHex
    var hadPreviousJournal = false
    var stagedJournal: PendingLocalGroupDeleteCleanup? = null
    return runCatchingCancellable {
        stageAndDeleteLocalGroup(
            attempt,
            LocalGroupDeleteOperations(
                previous = {
                    withContext(Dispatchers.IO) {
                        localGroupDeleteCleanupJournal.find(account, groupIdHex)
                    }.also { hadPreviousJournal = it != null }
                },
                present = present,
                prepare = prepare,
                stage = {
                    withContext(Dispatchers.IO) { localGroupDeleteCleanupJournal.stage(it) }
                    stagedJournal = it
                },
                delete = {
                    withRevokedPinnedTarget(accountRef = account, groupIdHex = groupIdHex) {
                        attempt.checkCurrent()
                        commitNativeGroupRemoval(request)
                    }
                },
                preflightFallback = request.mediaPreflightFallback(),
            ),
        )
    }.onFailure { failure ->
        if (failure.retiredChatTargetChanged() != null && !hadPreviousJournal) {
            stagedJournal?.let { staged ->
                withContext(Dispatchers.IO) { localGroupDeleteCleanupJournal.finish(staged) }
            }
        }
    }.getOrThrow()
}

/** Commits native local removal, re-verifying retired-predecessor identity under the group commit lock when bound. */
internal suspend fun WhiteNoiseAppState.commitNativeGroupRemoval(request: LocalGroupRemovalRequest) {
    val account = request.account
    val groupIdHex = request.groupIdHex
    when {
        request.requireRetiredPredecessor ->
            withGroupCommitLockHeld(account, groupIdHex) {
                requireRetiredPredecessorAtCommit(account, groupIdHex)
                marmotIo { deleteGroupLocal(account, groupIdHex) }
            }
        request.forgetProtocol -> request.onForgetResult(marmotIo { forgetGroupLocal(account, groupIdHex) })
        else -> marmotIo { deleteGroupLocal(account, groupIdHex) }
    }
}

/** Preserves history, refreshes the chat list with the current group, and asks the user to confirm departure. */
internal fun ChatsController.handleRetiredChatTargetChanged(
    row: ChatListRowFfi?,
    group: AppGroupRecordFfi? = null,
) {
    row?.let { foldChatRow(it) }
    group?.let { appState.attachedChatList.applyLocalGroupUpdate(it) }
    appState.presentTransient(
        R.string.toast_chat_changed_confirm_departure,
        kind = TransientNoticeKind.Information,
    )
}

/** Handles failed local chat-list removal without retrying a superseded retired-predecessor delete. */
@Suppress("LongParameterList")
internal fun ChatsController.handleLocalChatListRemovalFailure(
    account: String,
    groupIdHex: String,
    failure: Throwable,
    nativeCommitted: Boolean,
    removedSnapshot: RemovedChatRowSnapshot?,
    wording: LocalRemovalWording,
    observer: LocalChatDeleteObserver,
    forgetProtocol: Boolean,
    requireNativeEligibility: Boolean,
    isCurrent: () -> Boolean,
) {
    val targetChanged = failure.retiredChatTargetChanged()
    if (targetChanged == null) appState.schedulePendingLocalGroupDeleteCleanup(retryTransport = true)
    if (isCurrent()) {
        if (nativeCommitted) {
            removeChatRow(groupIdHex, removal = MembershipRemoval.LocalDeletion)
            finishRemovedChatRowClientState(groupIdHex)
        } else {
            removedSnapshot?.let(this::restoreRemovedChatRow)
        }
    }
    if (failure is CancellationException) throw failure
    if (targetChanged != null) {
        if (isCurrent()) {
            handleRetiredChatTargetChanged(targetChanged.row, targetChanged.group)
            observer.onFailure(failure)
        }
        return
    }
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
}
