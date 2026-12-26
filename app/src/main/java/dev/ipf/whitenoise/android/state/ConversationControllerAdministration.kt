package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun ConversationController.canAdministerMembersFromAuthoritativeRoster(): Boolean =
    memberRosterState == GroupRosterLoadState.READY &&
        !isDm &&
        isSelfMember &&
        isSelfAdmin &&
        !group.pendingConfirmation &&
        !group.disbanding &&
        !group.isRetired

internal fun ConversationController.authoritativeAdministrationTarget(targetMemberIdHex: String): AppGroupMemberRecordFfi? {
    if (!canAdministerMembersFromAuthoritativeRoster() || targetMemberIdHex.isBlank()) return null
    return members.singleOrNull { member ->
        member.memberIdHex.equals(targetMemberIdHex, ignoreCase = true)
    }
}

internal fun ConversationController.presentRosterChanged(
    @StringRes title: Int,
) {
    lastMutationError =
        ErrorPresentation(
            message = AppText.Resource(R.string.toast_group_roster_changed),
            report = "White Noise error report\noperation=GROUP_ROSTER_UPDATE\nerror=STALE_STATE",
        )
    appState.present(title, R.string.toast_group_roster_changed)
}

/** Keeps a returned but unverifiable member change visible in Details and Members. */
internal fun ConversationController.presentUnconfirmedRosterChange(
    @StringRes title: Int,
    operationCode: String,
) {
    val detail = R.string.toast_group_member_change_unconfirmed
    lastMutationError =
        ErrorPresentation(
            message = AppText.Resource(detail),
            report = "White Noise error report\noperation=$operationCode\nerror=UNCONFIRMED",
        )
    appState.present(title, detail)
}

internal suspend fun ConversationController.resolveCanonicalInviteRefs(
    memberRefs: List<String>,
    diagnostic: DmCreationAttempt? = null,
    resolve: suspend (String) -> String? = appState::resolveAccountIdHex,
): List<String>? =
    try {
        canonicalGroupInviteRefs(memberRefs, resolve)
    } catch (throwable: Throwable) {
        diagnostic?.failed(DmCreationPhase.RECIPIENTS, throwable)
        throwable.rethrowIfCancellation()
        recordMutationFailure(R.string.toast_couldnt_add_members, "GROUP_INVITE_RESOLVE", throwable)
        null
    }

/** Says how a change of an admin role ended. Returns whether it is done, which one still being sent is not. */
internal fun ConversationController.presentAdminCommitOutcome(
    outcome: GroupAdministrationCommitOutcome,
    adminAdded: Boolean,
): Boolean =
    when (outcome) {
        GroupAdministrationCommitOutcome.COMMITTED -> {
            presentConversationTransient(
                if (adminAdded) R.string.toast_admin_added else R.string.toast_admin_removed,
            )
            true
        }
        GroupAdministrationCommitOutcome.STILL_SENDING -> {
            conversationAccountRef?.let { appState.presentGroupChangeStillSending(it, group.groupIdHex) }
            false
        }
        GroupAdministrationCommitOutcome.ROSTER_CHANGED -> {
            presentRosterChanged(R.string.toast_couldnt_update_admin)
            false
        }
        GroupAdministrationCommitOutcome.KEEP_ONE_ADMIN -> {
            appState.present(
                R.string.toast_keep_one_admin,
                R.string.toast_promote_before_removing_admin,
            )
            false
        }
        GroupAdministrationCommitOutcome.NO_CHANGE -> false
    }

/** Keep error copy independent of native invitation and reconciliation ownership. */
internal fun ConversationController.presentInviteFailure(
    throwable: Throwable,
    refs: List<String>,
): Boolean {
    if (isDuplicateSignatureKeyError(throwable.message.orEmpty())) {
        // MLS rejected the add commit because the proposed member
        // already holds a seat (or their signing key collides with
        // an existing member's). The UI pre-checks membership, but a
        // race or key collision can still land here — surface plain
        // language with the resolved name instead of the raw
        // CreateCommitError(ProposalValidationError(...)) enum (#899).
        val name = duplicateSignatureKeyDisplayName(refs, appState::displayName)
        recordMutationFailure(
            R.string.toast_couldnt_add_members,
            "GROUP_INVITE_DUPLICATE_MEMBER",
            throwable,
            AppText.Resource(R.string.toast_couldnt_add_member_duplicate_detail, listOf(name)),
        )
    } else {
        val singleName =
            if (throwable is MarmotKitException.InvalidKeyPackageEvent) {
                refs.singleOrNull()?.let(appState::displayName)
            } else {
                null
            }
        recordMutationFailure(
            R.string.toast_couldnt_add_members,
            "GROUP_INVITE_MEMBER",
            throwable,
            inviteFailureDetail(throwable, appState::displayName, singleName),
        )
    }
    return false
}

/**
 * Reports MDK's acceptance of the invite commit, never the recipients' delivery. A partial invite still reports the
 * skipped people first, keeping a queued or unconfirmed commit visible beside them.
 */
internal fun ConversationController.presentInviteAccepted(
    skipped: AppText?,
    acceptance: InviteAcceptance,
) {
    val account = conversationAccountRef ?: return
    if (skipped == null) {
        appState.presentConversationTransient(
            account,
            group.groupIdHex,
            acceptance.singleInviteTitle(),
            kind = acceptance.noticeKind(),
        )
    } else {
        appState.presentConversationTransient(
            account,
            group.groupIdHex,
            R.string.toast_some_members_not_added,
            acceptance.withSkippedDetail(skipped),
            kind = TransientNoticeKind.Partial,
        )
    }
}

/** These typed key, routing, lookup and admission rejections happen before the native membership commit. */
private fun ConversationController.inviteReplyNeedsReconciliation(throwable: Throwable): Boolean =
    when (throwable) {
        is MarmotKitException.MissingKeyPackage,
        is MarmotKitException.MissingMemberInboxRoute,
        is MarmotKitException.InvalidKeyPackageEvent,
        is MarmotKitException.DirectoryLookupIncomplete,
        is MarmotKitException.GroupCatchingUp,
        is MarmotKitException.GroupCommitUndelivered,
        is MarmotKitException.GroupCommitPending,
        -> false
        else -> true
    }

/** A definite all-skipped result cannot be reconciled against membership changed by another invitation. */
internal fun ConversationController.canReconcileInviteReply(
    nativeInvoked: Boolean,
    absentBefore: Boolean,
    failure: Throwable,
): Boolean =
    nativeInvoked &&
        absentBefore &&
        failure !is NoGroupMembersSelectedException &&
        inviteReplyNeedsReconciliation(failure)

/**
 * Read actual membership after an uncertain reply and return the requested people still absent. Someone an active
 * invite plan still holds as pending or in flight counts as accepted: MDK queued them and adds them in a later batch.
 * Initial admin roles are checked only for people already on the roster.
 */
internal suspend fun ConversationController.reconcileInitialAdminInvite(
    refs: List<String>,
    admins: List<String>,
    excludePlanIds: Set<String>? = emptySet(),
): List<String>? {
    val beforeRead = mutationPresentation.groupAuthorityEpoch
    if (!refreshManagementState() || mutationPresentation.groupAuthorityEpoch == beforeRead || !membersVerified) {
        return null
    }
    var rostered = refs.filter { ref -> members.any { it.memberIdHex.equals(ref, ignoreCase = true) } }
    val planMatch = queuedInPlans(refs - rostered.toSet(), admins, excludePlanIds)
    if (planMatch.settledInPlan) {
        val beforeRecheck = mutationPresentation.groupAuthorityEpoch
        if (refreshManagementState() && mutationPresentation.groupAuthorityEpoch != beforeRecheck && membersVerified) {
            rostered = refs.filter { ref -> members.any { it.memberIdHex.equals(ref, ignoreCase = true) } }
        }
    }
    val absent = refs.filterNot { it in rostered || it in planMatch.queued }
    val rosteredAdmins = admins.filter { admin -> rostered.any { it.equals(admin, ignoreCase = true) } }
    val rolesMatch = rosteredAdmins.all { ref -> group.admins.any { it.equals(ref, ignoreCase = true) } }
    return absent.takeIf { it.size < refs.size && rolesMatch }
}

/** Native capabilities stay unknown when local terminal reconciliation changes their returned group. */
internal fun ConversationController.applyManagementSnapshot(
    account: String,
    details: GroupDetailsFfi,
    management: GroupManagementStateFfi,
): Boolean =
    androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
        val applied = applyMutationDetails(account, details, freshLeaveReadback = true)
        if (applied) {
            // Local edits affect presentation only. Any other divergence still invalidates capabilities.
            val native = details.group
            val displayed = native.copy(name = group.name, description = group.description)
            managementState = management.takeIf { group == displayed }
        }
        applied && managementState != null
    }

/** Called inside the existing commit lock; a failed read never reuses the previous permission frontier. */
internal suspend fun ConversationController.refreshRemovalAuthority(
    refresh: Boolean,
    ownsPresentation: () -> Boolean,
    retrySuperseded: Boolean = false,
): Boolean {
    if (!refresh) return true
    return ownsPresentation() &&
        run {
            val epoch = mutationPresentation.groupAuthorityEpoch
            when (readManagementSnapshot()) {
                ManagementSnapshotRead.APPLIED ->
                    mutationPresentation.groupAuthorityEpoch != epoch && ownsPresentation()
                ManagementSnapshotRead.SUPERSEDED ->
                    retrySuperseded &&
                        refreshRemovalAuthority(
                            refresh = true,
                            ownsPresentation = ownsPresentation,
                            retrySuperseded = false,
                        )
                ManagementSnapshotRead.UNAVAILABLE -> false
            }
        }
}

/**
 * Why ordinary outbound work is refused right now, or null when it may proceed: a blocked leave, or a group that is
 * disbanding or disbanded, the terminal states [canSendMessages] also refuses. Shared by every send path that does
 * not pass through the composer gate.
 */
@StringRes
internal fun ConversationController.outboundRefusal(): Int? =
    when {
        showsBlockedLeave -> blockedLeaveHint()
        group.reinitialized -> R.string.group_upgrade_history
        group.disbanded -> R.string.conversation_disbanded_notice
        group.disbanding -> R.string.conversation_disbanding_notice
        else -> null
    }

/** Matches the blocked-leave notice: a cancelled or cleared block that only awaits readback asks for Refresh. */
@StringRes
internal fun ConversationController.blockedLeaveHint(): Int =
    if (blockedLeaveNeedsReadback) R.string.group_leave_refresh_hint else R.string.group_leave_blocked_hint

/** Check the action owner again under the native group lock before canceling or retrying readback. */
internal suspend fun ConversationController.cancelNativeBlockedLeave(
    account: String,
    groupId: String,
): Boolean =
    appState.withGroupCommitLock(account, groupId) {
        if (!ownsBlockedLeaveAction(account, groupId) || !canCancelBlockedLeave) return@withGroupCommitLock false
        if (!blockedLeaveNeedsReadback) {
            appState.marmotIo { cancelLeave(account, groupId) }
            memberRosterRefreshGeneration.advance()
            managementStateLifetime.advance()
            cancelledLeaveAwaitingRoster = observedBlockedLeave
        }
        true
    }

/** Reject work from a retired conversation, account or runtime. */
internal fun ConversationController.ownsBlockedLeaveAction(
    account: String,
    groupId: String,
): Boolean =
    acceptsConversationActionOwner(account, groupId) &&
        appState.activeAccountRef == account &&
        appState.runtimeGeneration == conversationRuntimeGeneration

/** Finish the already-granted transfer even if its caller is cancelled, and say whether a relay has the step-down. */
internal suspend fun ConversationController.completeAdminTransfer(
    account: String,
    target: String,
): GroupAdministrationCommitOutcome =
    withContext(NonCancellable) {
        val demoteResult =
            try {
                appState.runGroupChange(
                    account,
                    group.groupIdHex,
                    actionLabel = R.string.transfer_admin,
                    affectedMemberIds = listOf(target),
                ) {
                    appState.marmotIo(MarmotTraceSection.SELF_DEMOTE_ADMIN) {
                        selfDemoteAdminDetailed(account, group.groupIdHex)
                    }
                }
            } catch (declined: GroupChangeDeclinedException) {
                // Waiting leaves both admins: report the partial transfer, not a quiet cancel.
                throw declined.refusal
            }
        applyMutationDetails(account, demoteResult.details)
        demoteResult.adminOutcome()
    }
