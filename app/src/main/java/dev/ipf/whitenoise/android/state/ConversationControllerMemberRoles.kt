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
    if (isMemberMutationPending(member.memberIdHex)) return false
    val change = SetAdmin(member.memberIdHex, admin)
    if (!admin && isAdmin(member) && GroupProjector.revokeWouldDepleteAdmins(group, member, memberCount)) {
        return presentAdminCommitOutcome(owner, GroupAdministrationCommitOutcome.KEEP_ONE_ADMIN, adminAdded = false)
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
    appState.withMemberChangeLock(owner.accountRef, owner.groupIdHex) {
        var invoked = false
        try {
            withStartingRosterAuthority(owner, refresh) {
                val refusal = adminChangeRefusal(change)
                if (refusal != null) {
                    this@commitQueuedAdminChange.presentAdminRefusal(owner, refusal, change.admin)
                    return@withStartingRosterAuthority GroupRosterChangeResult(listOf(false))
                }
                val result = invokeQueuedAdminChange(this@commitQueuedAdminChange, owner, change) { invoked = true }
                val accepted = result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                if (!maySendRosterChange(owner)) {
                    // Without a roster to read, only a change MDK did not confirm needs a notice.
                    if (!accepted) {
                        this@commitQueuedAdminChange
                            .reportHiddenRosterFailure(owner, R.string.toast_couldnt_update_admin)
                    }
                    return@withStartingRosterAuthority GroupRosterChangeResult(listOf(false))
                }
                settleKeptRosterChange(owner, result)?.let { return@withStartingRosterAuthority it }
                if (applyConfirmedAdminChange(owner, change, result)) {
                    if (ownsRosterChange(owner)) {
                        presentAdminCommitOutcome(owner, GroupAdministrationCommitOutcome.COMMITTED, change.admin)
                    }
                    GroupRosterChangeResult(listOf(true))
                } else {
                    this@commitQueuedAdminChange.reconcileAdminChange(owner, change, accepted = accepted)
                }
            } ?: refusedAdminChange(owner, unread = true)
        } catch (refused: QueuedRosterChangedException) {
            refusedAdminChange(owner, refused.unread)
        } catch (declined: GroupChangeDeclinedException) {
            reportUnconsentedRosterChange(owner, R.string.toast_couldnt_update_admin, declined)
            GroupRosterChangeResult(listOf(false))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            failedAdminChange(owner, change, invoked, failure)
        }
    }

/** Applies the response and checks that it establishes the reviewed role. */
private fun ConversationController.applyConfirmedAdminChange(
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    result: GroupMutationResultFfi,
): Boolean =
    applyMutationDetails(owner.accountRef, result.details) &&
        result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN &&
        authoritativeAdminRoleMatches(change)

/** Sends the exact reviewed member role change and rechecks it before acknowledging consent. */
private suspend fun ConversationController.invokeQueuedAdminChange(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    change: SetAdmin,
    onInvoked: () -> Unit,
): GroupMutationResultFfi {
    val mayAsk = origin.rosterQuestionCheck(owner)
    return appState.runGroupChange(
        owner.accountRef,
        owner.groupIdHex,
        stillWanted = mayAsk,
        actionLabel = if (change.admin) R.string.make_admin else R.string.remove_admin,
        affectedMemberIds = listOf(change.memberIdHex),
        recheckBeforeAcknowledgement = {
            origin.recheckQueuedRosterConsent(owner, mayAsk) { adminChangeRefusal(change) == null }
        },
    ) {
        val trace = if (change.admin) MarmotTraceSection.PROMOTE_ADMIN else MarmotTraceSection.DEMOTE_ADMIN
        appState.marmotIo(trace) {
            origin.requireAdminChangeOwner(owner)
            onInvoked()
            if (change.admin) {
                promoteAdminDetailed(owner.accountRef, owner.groupIdHex, change.memberIdHex)
            } else {
                demoteAdminDetailed(owner.accountRef, owner.groupIdHex, change.memberIdHex)
            }
        }
    }
}

/** Checks the originating owner at the first native call, before an acknowledged retry is admitted. */
private suspend fun ConversationController.requireAdminChangeOwner(owner: GroupRosterQueueOwner) {
    if (!isAdmittedGroupChange() && !mayStartRosterChange(owner)) {
        throw CancellationException("Group roster owner changed")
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

/** Reports a refusal before any role change was sent. */
private fun ConversationController.refusedAdminChange(
    owner: GroupRosterQueueOwner,
    unread: Boolean,
): GroupRosterChangeResult {
    reportRosterFailure(owner, R.string.toast_couldnt_update_admin) {
        presentRosterRefusal(R.string.toast_couldnt_update_admin, ADMIN_UPDATE_OPERATION, unread)
    }
    return GroupRosterChangeResult(listOf(false), authorityUncertain = true)
}

/** Explains a refused role change. One that already matches the roster needs no notice. */
private fun ConversationController.presentAdminRefusal(
    owner: GroupRosterQueueOwner,
    refusal: GroupAdministrationCommitOutcome,
    adminAdded: Boolean,
) {
    if (refusal == GroupAdministrationCommitOutcome.NO_CHANGE) return
    reportRosterFailure(owner, R.string.toast_couldnt_update_admin) {
        presentAdminCommitOutcome(owner, refusal, adminAdded)
    }
}

/** Steps this account down as admin while another admin remains, asking first if MDK holds it back. */
suspend fun ConversationController.stepDownAsAdmin(): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val owner = currentRosterChangeOwner() ?: return@withMutationLockResult false
        val account = owner.accountRef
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
                    result.adminOutcome()
                }
            presentAdminCommitOutcome(owner, outcome, adminAdded = false)
        }.getOrElse { failure ->
            val done = roleChangeDoneWithoutReply(owner, SetAdmin(activeAccountIdHex, admin = false), failure)
            if (done) {
                presentAdminCommitOutcome(owner, GroupAdministrationCommitOutcome.COMMITTED, adminAdded = false)
            } else if (ownsRosterChange(owner)) {
                recordMutationFailure(R.string.toast_couldnt_update_admin, "GROUP_SELF_DEMOTE", failure)
            }
            done
        }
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
 * "couldn't update admin" copy. While no relay has the grant, MDK refuses
 * another change, so the transfer stops there and says that the grant is
 * still being sent. The caller (active account) must be an admin; the
 * target must not already be one.
 */
@Suppress("MaxLineLength")
suspend fun ConversationController.transferAdmin(member: AppGroupMemberRecordFfi): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val owner = currentRosterChangeOwner() ?: return@withMutationLockResult false
        val account = owner.accountRef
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
            val outcome =
                appState.withGroupCommitLock(account, group.groupIdHex) {
                    val currentMember = authoritativeAdministrationTarget(target)
                    if (currentMember == null ||
                        !GroupProjector.canTransferAdminTo(group, currentMember, activeAccountIdHex)
                    ) {
                        return@withGroupCommitLock GroupAdministrationCommitOutcome.ROSTER_CHANGED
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
                    grantedBeforeDemote = !groupChangeStillSending(promoteResult)
                    applyMutationDetails(account, promoteResult.details)
                    if (!grantedBeforeDemote) return@withGroupCommitLock promoteResult.adminOutcome()
                    // The grant has already landed on the MLS group. If the scope is
                    // cancelled now, skipping the demote would strand both accounts as
                    // admin without telling the caller (runCatchingCancellable propagates
                    // cancellation past the partial-state branch). Run it to completion.
                    completeAdminTransfer(account, target)
                }
            presentTransferOutcome(owner, outcome)
        }.getOrElse { failure -> settleFailedTransfer(owner, target, grantedBeforeDemote, failure) }
    }

/** Settles a transfer that ended in [failure], after the grant when [granted]. Returns whether both changes are done. */
private suspend fun ConversationController.settleFailedTransfer(
    owner: GroupRosterQueueOwner,
    target: String,
    granted: Boolean,
    failure: Throwable,
): Boolean {
    val stepDown = SetAdmin(conversationAccountIdHex.orEmpty(), admin = false)
    val underWay = if (granted) stepDown else SetAdmin(target, admin = true)
    val landed = roleChangeDoneWithoutReply(owner, underWay, failure)
    if (granted && landed) return presentTransferOutcome(owner, GroupAdministrationCommitOutcome.COMMITTED)
    if (ownsRosterChange(owner)) {
        if (granted || landed) {
            // The target is an admin now but this account still is too, so the user can try to step down again.
            recordMutationFailure(R.string.toast_granted_but_couldnt_step_down, "GROUP_ADMIN_TRANSFER_STEP_DOWN", failure)
        } else {
            recordMutationFailure(R.string.toast_couldnt_update_admin, "GROUP_ADMIN_TRANSFER", failure)
        }
    }
    return false
}

/** Reports a transfer that reached its end, while [owner] has the screen. Returns whether both changes are done. */
private fun ConversationController.presentTransferOutcome(
    owner: GroupRosterQueueOwner,
    outcome: GroupAdministrationCommitOutcome,
): Boolean {
    val done = outcome == GroupAdministrationCommitOutcome.COMMITTED
    when {
        !ownsRosterChange(owner) -> Unit
        done -> presentConversationTransient(R.string.toast_admin_transferred)
        outcome == GroupAdministrationCommitOutcome.STILL_SENDING ->
            appState.presentGroupChangeStillSending(owner.accountRef, owner.groupIdHex)
        else ->
            appState.present(R.string.toast_couldnt_update_admin, R.string.toast_cant_transfer_admin, copyable = true)
    }
    return done
}
