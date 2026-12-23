package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation.SetAdmin
import kotlinx.coroutines.CancellationException

/** Promotes or demotes another member in order with the other reviewed roster changes. */
suspend fun ConversationController.setMemberAdmin(
    member: AppGroupMemberRecordFfi,
    admin: Boolean,
): Boolean {
    val owner = rosterAdmissionOwner(R.string.toast_couldnt_update_admin) ?: return false
    val change = SetAdmin(member.memberIdHex, admin)
    if (!admin && isAdmin(member) && GroupProjector.revokeWouldDepleteAdmins(group, member, memberCount)) {
        return presentAdminCommitOutcome(GroupAdministrationCommitOutcome.KEEP_ONE_ADMIN, adminAdded = false)
    }
    return submitRosterChange(owner, change) { _, refresh ->
        optimisticGroupRosterMutation.track(change) { commitQueuedAdminChange(owner, change, refresh) }
    }
}

/** Serializes one reviewed role change with the other membership commands. */
@Suppress("TooGenericExceptionCaught")
private suspend fun ConversationController.commitQueuedAdminChange(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    refresh: Boolean,
): GroupRosterChangeResult =
    appState.withGroupCommitLock(owner.accountRef, owner.groupIdHex) {
        var invoked = false
        try {
            withRosterChangeAuthority(owner, refresh, null) {
                val refusal = adminChangeRefusal(change)
                if (refusal != null) {
                    return@withRosterChangeAuthority GroupRosterChangeResult(
                        listOf(presentAdminCommitOutcome(refusal, adminAdded = change.admin)),
                    )
                }
                val result = invokeQueuedAdminChange(this@commitQueuedAdminChange, owner, change) { invoked = true }
                val applied = ownsRosterChange(owner) && applyMutationDetails(owner.accountRef, result.details)
                if (applied &&
                    result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN &&
                    authoritativeAdminRoleMatches(change)
                ) {
                    val confirmed = presentAdminCommitOutcome(GroupAdministrationCommitOutcome.COMMITTED, change.admin)
                    GroupRosterChangeResult(listOf(confirmed))
                } else {
                    this@commitQueuedAdminChange.reconcileAdminChange(owner, change)
                }
            } ?: unconfirmedAdminChange(owner)
        } catch (_: QueuedRosterChangedException) {
            if (ownsRosterChange(owner)) presentRosterChanged(R.string.toast_couldnt_update_admin)
            GroupRosterChangeResult(listOf(false), authorityUncertain = true)
        } catch (_: GroupChangeDeclinedException) {
            GroupRosterChangeResult(listOf(false))
        } catch (failure: Throwable) {
            failure.rethrowIfCancellation()
            if (invoked && ownsRosterChange(owner)) {
                reconcileAdminChange(owner, change)
            } else {
                if (ownsRosterChange(owner)) {
                    recordMutationFailure(R.string.toast_couldnt_update_admin, "GROUP_MEMBER_ADMIN_UPDATE", failure)
                }
                GroupRosterChangeResult(listOf(false))
            }
        }
    }

/** Sends the exact reviewed member role change and rechecks it before acknowledging consent. */
private suspend fun ConversationController.invokeQueuedAdminChange(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    onInvoked: () -> Unit,
): GroupMutationResultFfi =
    appState.runGroupChange(
        owner.accountRef,
        owner.groupIdHex,
        stillWanted = { origin.ownsRosterChange(owner) },
        actionLabel = if (change.admin) R.string.make_admin else R.string.remove_admin,
        affectedMemberIds = listOf(change.memberIdHex),
        recheckBeforeAcknowledgement = {
            origin.recheckQueuedRosterConsent(owner) { adminChangeRefusal(change) == null }
        },
    ) {
        val trace = if (change.admin) MarmotTraceSection.PROMOTE_ADMIN else MarmotTraceSection.DEMOTE_ADMIN
        appState.marmotIo(trace) {
            if (!isAdmittedGroupChange() && !origin.ownsRosterChange(owner)) {
                throw CancellationException("Group roster owner changed")
            }
            onInvoked()
            if (change.admin) {
                promoteAdminDetailed(owner.accountRef, owner.groupIdHex, change.memberIdHex)
            } else {
                demoteAdminDetailed(owner.accountRef, owner.groupIdHex, change.memberIdHex)
            }
        }
    }

/** Rechecks the target and the last-admin constraint against the current roster. */
private fun ConversationController.adminChangeRefusal(change: SetAdmin): GroupAdministrationCommitOutcome? {
    val current =
        authoritativeAdministrationTarget(change.memberIdHex)
            ?: return GroupAdministrationCommitOutcome.ROSTER_CHANGED
    return when {
        GroupProjector.isAdmin(group, current) == change.admin -> GroupAdministrationCommitOutcome.NO_CHANGE
        !change.admin && GroupProjector.revokeWouldDepleteAdmins(group, current, memberCount) ->
            GroupAdministrationCommitOutcome.KEEP_ONE_ADMIN
        else -> null
    }
}

/** Verifies the requested role after a native reply cannot establish the settled state. */
private suspend fun ConversationController.reconcileAdminChange(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
): GroupRosterChangeResult =
    withRosterChangeAuthority(owner, true, null) {
        val confirmed = authoritativeAdminRoleMatches(change)
        if (confirmed) {
            presentAdminCommitOutcome(GroupAdministrationCommitOutcome.COMMITTED, change.admin)
        } else {
            presentRosterChanged(R.string.toast_couldnt_update_admin)
        }
        GroupRosterChangeResult(listOf(confirmed))
    } ?: unconfirmedAdminChange(owner)

/** Requires a verified member and the exact reviewed role. */
private fun ConversationController.authoritativeAdminRoleMatches(change: SetAdmin): Boolean {
    val member = members.singleOrNull { it.memberIdHex.equals(change.memberIdHex, ignoreCase = true) } ?: return false
    return membersVerified && GroupProjector.isAdmin(group, member) == change.admin
}

/** Leaves the role unconfirmed and reports the reason only to the same owner. */
private fun ConversationController.unconfirmedAdminChange(owner: GroupRosterQueueOwner): GroupRosterChangeResult {
    if (ownsRosterChange(owner)) {
        appState.present(R.string.toast_couldnt_update_admin, R.string.toast_group_member_change_unconfirmed)
    }
    return GroupRosterChangeResult(listOf(false), authorityUncertain = true)
}

/** Steps this account down as admin while another admin remains, asking first if MDK holds it back. */
suspend fun ConversationController.stepDownAsAdmin(): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val activeAccountIdHex = conversationAccountIdHex ?: return@withMutationLockResult false
        if (!GroupProjector.isAdminRef(group, activeAccountIdHex)) return@withMutationLockResult false
        if (group.admins.distinctBy { it.lowercase() }.size <= 1) {
            appState.present(R.string.toast_keep_one_admin, R.string.toast_promote_before_removing_admin)
            return@withMutationLockResult false
        }
        runCatchingCancellable {
            val outcome =
                appState.withGroupCommitLock(account, group.groupIdHex) {
                    if (!canAdministerMembersFromAuthoritativeRoster()) {
                        return@withGroupCommitLock GroupAdministrationCommitOutcome.ROSTER_CHANGED
                    }
                    if (group.admins.distinctBy { it.lowercase() }.size <= 1) {
                        return@withGroupCommitLock GroupAdministrationCommitOutcome.KEEP_ONE_ADMIN
                    }
                    val result =
                        appState.runGroupChange(
                            account,
                            group.groupIdHex,
                            actionLabel = R.string.step_down_as_admin,
                        ) {
                            appState.marmotIo(MarmotTraceSection.SELF_DEMOTE_ADMIN) {
                                selfDemoteAdminDetailed(account, group.groupIdHex)
                            }
                        }
                    applyMutationDetails(account, result.details)
                    GroupAdministrationCommitOutcome.COMMITTED
                }
            presentAdminCommitOutcome(outcome, adminAdded = false)
        }.onFailure {
            recordMutationFailure(R.string.toast_couldnt_update_admin, "GROUP_SELF_DEMOTE", it)
        }.getOrDefault(false)
    }

/**
 * Transfer admin to [member]: grant them admin, then step down ourselves.
 *
 * Ordering is enforced — grant first, self-demote second — so the group is
 * never momentarily left with no admin (which the engine would reject and
 * which would strand the sole-admin transfer the Leave-group flow depends
 * on, issue #417). If the grant succeeds but the self-demote fails, the
 * target keeps the admin rights they were just given and we surface a
 * partial-failure toast naming the mid-state rather than the generic
 * "couldn't update admin" copy. The caller (active account) must be an
 * admin; the target must not already be one.
 */
@Suppress("MaxLineLength")
suspend fun ConversationController.transferAdmin(member: AppGroupMemberRecordFfi): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val activeAccountIdHex = conversationAccountIdHex
        // promote_admin / self_demote_admin sign the new admin list onto
        // the MLS group, so the grant target needs a Nostr pubkey hex, not
        // a local-account label. memberIdHex is always the hex.
        val target = member.memberIdHex
        if (!GroupProjector.canTransferAdminTo(group, member, activeAccountIdHex)) {
            // Already an admin, the active account isn't an admin, or the
            // target is the active account itself. Nothing to transfer.
            appState.present(R.string.toast_couldnt_update_admin, R.string.toast_cant_transfer_admin, copyable = true)
            return@withMutationLockResult false
        }
        // Tracks whether the grant landed before the self-demote attempt so
        // a self-demote failure reports the partial state honestly.
        var grantedBeforeDemote = false
        runCatchingCancellable {
            val transferCommitted =
                appState.withGroupCommitLock(account, group.groupIdHex) {
                    val currentMember =
                        authoritativeAdministrationTarget(target)
                            ?: return@withGroupCommitLock false
                    if (!GroupProjector.canTransferAdminTo(group, currentMember, activeAccountIdHex)) {
                        return@withGroupCommitLock false
                    }
                    val promoteResult =
                        appState.runGroupChange(
                            account,
                            group.groupIdHex,
                            actionLabel = R.string.transfer_admin,
                            affectedMemberIds = listOf(target),
                        ) {
                            appState.marmotIo(MarmotTraceSection.PROMOTE_ADMIN) {
                                promoteAdminDetailed(account, group.groupIdHex, target)
                            }
                        }
                    grantedBeforeDemote = true
                    applyMutationDetails(account, promoteResult.details)
                    // The grant has already landed on the MLS group. If the scope is
                    // cancelled now, skipping the demote would strand both accounts as
                    // admin without telling the caller (runCatchingCancellable propagates
                    // cancellation past the partial-state branch). Run it to completion.
                    completeAdminTransfer(account, target)
                    true
                }
            if (!transferCommitted) {
                appState.present(
                    R.string.toast_couldnt_update_admin,
                    R.string.toast_cant_transfer_admin,
                    copyable = true,
                )
                return@runCatchingCancellable false
            }
            presentConversationTransient(R.string.toast_admin_transferred)
            true
        }.onFailure {
            if (grantedBeforeDemote) {
                // Target is now an admin but we couldn't step down. Tell the user
                // so they can retry the step-down (or revoke the grant).
                recordMutationFailure(
                    R.string.toast_granted_but_couldnt_step_down,
                    "GROUP_ADMIN_TRANSFER_STEP_DOWN",
                    it,
                )
            } else {
                recordMutationFailure(R.string.toast_couldnt_update_admin, "GROUP_ADMIN_TRANSFER", it)
            }
        }.getOrDefault(false)
    }
