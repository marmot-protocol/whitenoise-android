package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.CreationOperation
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationFailure
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.diagnostics.traceInvitation

/**
 * Invites the reviewed recipients. The picker supplies canonical IDs and can leave on [onAdmitted]. The optional
 * [onCommitReserved] callback still runs only while the invitation holds the group commit lock.
 */
@Suppress("LongParameterList")
suspend fun ConversationController.inviteMembers(
    memberRefs: List<String>,
    addAsAdmin: Boolean = false,
    initialAdminRefs: List<String> = if (addAsAdmin) memberRefs else emptyList(),
    memberLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    onCommitReserved: () -> Unit = {},
    onAdmitted: (() -> Unit)? = null,
): Boolean {
    val diagnostic = DmCreationInteraction(operation = CreationOperation.GROUP_INVITE).nextAttempt()
    return diagnostic.traceInvitation {
        diagnostic.record(DmCreationPhase.ROSTER, DmCreationOutcome.START)
        val owner = rosterAdmissionOwner(R.string.toast_couldnt_add_members)
        if (owner == null || !canAdministerMembersFromAuthoritativeRoster()) {
            diagnostic.record(DmCreationPhase.ROSTER, DmCreationOutcome.FAILURE, DmCreationFailure.UNKNOWN)
            return@traceInvitation false
        }
        diagnostic.record(DmCreationPhase.ROSTER, DmCreationOutcome.SUCCESS)
        diagnostic.record(DmCreationPhase.RECIPIENTS, DmCreationOutcome.START)
        val resolve = reviewedInviteResolver(usesPickerIds = onAdmitted != null)
        val requested = resolveCanonicalInviteRefs(memberRefs, diagnostic, resolve) ?: return@traceInvitation false
        if (!canQueueInvitations(owner, requested)) {
            diagnostic.record(DmCreationPhase.RECIPIENTS, DmCreationOutcome.SUCCESS)
            return@traceInvitation false
        }
        // A pending removal changes the roster shown in Members, but its seat is still occupied until native confirms.
        val refs = if (onAdmitted != null) unrosteredInviteRefs(requested) else requested
        if (refs.isEmpty()) {
            diagnostic.record(DmCreationPhase.RECIPIENTS, DmCreationOutcome.SUCCESS)
            return@traceInvitation inviteRefused(owner, diagnostic, unread = false)
        }
        val localInvite = OptimisticGroupRosterMutation.Invite(refs, memberLabels)
        submitRosterChange(owner, localInvite, onAdmitted ?: {}) { turn, refreshAuthority ->
            val pending = turn.pendingInvite() ?: return@submitRosterChange GroupRosterChangeResult(listOf(false))
            optimisticGroupRosterMutation.track(pending) {
                val originalAdmins =
                    resolveCanonicalInviteRefs(initialAdminRefs, diagnostic, resolve)
                        ?: return@track GroupRosterChangeResult(listOf(false))
                diagnostic.record(DmCreationPhase.RECIPIENTS, DmCreationOutcome.SUCCESS)
                val adminsFromSelection =
                    originalAdmins.all { admin -> requested.any { it.equals(admin, ignoreCase = true) } }
                val reviewed =
                    ReviewedQueuedInvite(
                        owner = owner,
                        adminTargets = originalAdmins,
                        adminsFromSelection = adminsFromSelection,
                        excludeRostered = onAdmitted != null || refreshAuthority,
                        onCommitReserved = onCommitReserved,
                        diagnostic = diagnostic,
                    )
                commitQueuedInvite(reviewed, turn, refreshAuthority)
            }
        }
    }
}

/** Shares one canonical lookup per selected ref, including the reviewed admin subset. */
private fun ConversationController.reviewedInviteResolver(usesPickerIds: Boolean): suspend (String) -> String? {
    val resolved = mutableMapOf<String, String?>()
    return { ref ->
        resolved.getOrPut(ref) {
            val pickerId = if (usesPickerIds) canonicalAccountIdHexOrNull(ref) else null
            pickerId ?: appState.resolveAccountIdHex(ref)
        }
    }
}

/** A resolved request may be queued only while its original owner still wants these recipients. */
private fun ConversationController.canQueueInvitations(
    owner: GroupRosterQueueOwner,
    requested: List<String>,
): Boolean {
    if (requested.isEmpty() || !ownsRosterChange(owner)) return false
    return !otherGroupMutationInFlight && !inviteAlreadyAdmitted(requested)
}

/** Captures the recipients' reviewed roles and the existing commit reservation callback for this turn. */
private class ReviewedQueuedInvite(
    val owner: GroupRosterQueueOwner,
    val adminTargets: List<String>,
    val adminsFromSelection: Boolean,
    val excludeRostered: Boolean,
    val onCommitReserved: () -> Unit,
    val diagnostic: DmCreationAttempt,
)

/** Retains only this turn's observed handoff and result for the ambiguous-reply reconciliation path. */
private class InviteCommitProgress(
    initialRefs: List<String>,
) {
    var refs = initialRefs
    var adminTargets = emptyList<String>()
    var memberLabels = emptyMap<String, SubmittedMemberLabel>()
    var authorityRead = false
    var nativeInvoked = false
    var nativeAccepted = false
    var absentBefore = false
    var preExistingPlanIds: Set<String>? = emptySet()
    var acceptance = InviteAcceptance.UNCONFIRMED

    val failurePhase: DmCreationPhase
        get() =
            when {
                nativeAccepted -> DmCreationPhase.PROJECTION
                nativeInvoked -> DmCreationPhase.CREATE
                else -> DmCreationPhase.RECIPIENTS
            }
}

/** Applies the accepted reply or reconciles an ambiguous outcome without spending the request twice. */
private suspend fun ConversationController.commitQueuedInvite(
    reviewed: ReviewedQueuedInvite,
    turn: GroupRosterChangeTurn,
    refreshAuthority: Boolean,
): GroupRosterChangeResult {
    val owner = reviewed.owner
    val account = owner.accountRef
    val runtimeGeneration = conversationRuntimeGeneration
    val activityId = pendingMembershipActivity?.id
    val progress = InviteCommitProgress(turn.pendingInvite()?.memberRefs.orEmpty())
    val diagnostic = reviewed.diagnostic
    return runCatchingCancellable(
        onCancellation = {
            diagnostic.record(progress.failurePhase, DmCreationOutcome.CANCELLED, DmCreationFailure.CANCELLED)
        },
    ) {
        try {
            check(reviewed.adminsFromSelection) { "Initial admin selection contains an unselected recipient" }
            val reply = inviteUnderChangeLock(reviewed, turn, progress, refreshAuthority)
            if (reply == null) {
                if (turn.pendingInvite() != null) {
                    inviteRefused(owner, diagnostic, unread = !progress.authorityRead)
                }
                GroupRosterChangeResult(listOf(false), authorityUncertain = refreshAuthority)
            } else {
                refreshPlanInvitePresentation(account, runtimeGeneration, reply, diagnostic)
                optimisticGroupRosterMutation.settleMembershipActivity(activityId)
                val presented =
                    ownsRosterChange(owner) &&
                        presentInviteResult(account, runtimeGeneration, reply, progress.memberLabels)
                val alreadyCompletedWithoutSummary =
                    reply.invite.summary == null && reply.plan?.status == AppInvitePlanStatusFfi.COMPLETED
                val hiddenFailure =
                    !reply.succeeded ||
                        (progress.acceptance == InviteAcceptance.UNCONFIRMED && !alreadyCompletedWithoutSummary)
                if (!presented && hiddenFailure) {
                    reportHiddenRosterFailure(owner, R.string.toast_couldnt_add_members)
                }
                GroupRosterChangeResult(
                    listOf(reply.succeeded),
                    authorityUncertain = progress.acceptance == InviteAcceptance.UNCONFIRMED,
                )
            }
        } catch (declined: GroupChangeDeclinedException) {
            diagnostic.failed(progress.failurePhase, declined)
            reportUnconsentedRosterChange(owner, R.string.toast_couldnt_add_members, declined)
            GroupRosterChangeResult(listOf(false))
        }
    }.getOrElse { failure ->
        diagnostic.failed(progress.failurePhase, failure)
        if (failure is QueuedRosterChangedException) {
            inviteRefused(owner, diagnostic, failure.unread)
            GroupRosterChangeResult(listOf(false), authorityUncertain = true)
        } else {
            reconcileQueuedInviteFailure(reviewed, progress, failure)
        }
    }
}

/**
 * Sends the invitation under the member change lock. A refused sign-out or wipe runs the locked part again, and only
 * its latest roster read counts.
 */
private suspend fun ConversationController.inviteUnderChangeLock(
    reviewed: ReviewedQueuedInvite,
    turn: GroupRosterChangeTurn,
    progress: InviteCommitProgress,
    refreshAuthority: Boolean,
): InviteMembersWithPlanResultFfi? {
    val owner = reviewed.owner
    return appState.withMemberChangeLock(owner.accountRef, owner.groupIdHex) {
        progress.authorityRead = false
        withStartingRosterAuthority(owner, refreshAuthority) {
            progress.authorityRead = true
            invokeQueuedInvite(this@inviteUnderChangeLock, reviewed, turn, progress)
        }
    }
}

/** Reserves the original target under a current authority view and hands off only the eligible subset. */
private suspend fun ConversationController.invokeQueuedInvite(
    origin: ConversationController,
    reviewed: ReviewedQueuedInvite,
    turn: GroupRosterChangeTurn,
    progress: InviteCommitProgress,
): InviteMembersWithPlanResultFfi? {
    if (turn.pendingInvite() == null) return null
    reviewed.onCommitReserved()
    val owner = reviewed.owner
    val stillAuthorized = { origin.mayStartRosterChange(owner) && canAdministerMembersFromAuthoritativeRoster() }
    return if (stillAuthorized()) {
        progress.preExistingPlanIds = snapshotExistingPlanIds()
        val pending = if (stillAuthorized()) turn.pendingInvite() else null
        pending?.let {
            val refs = if (reviewed.excludeRostered) unrosteredInviteRefs(it.memberRefs) else it.memberRefs
            progress.refs = refs
            if (refs.isEmpty()) null else writeQueuedInvite(origin, reviewed, turn, progress, it)
        }
    } else {
        null
    }
}

/** No local cancellation remains after handoff. Consent still rechecks the exact recipients at the lock. */
private suspend fun ConversationController.writeQueuedInvite(
    origin: ConversationController,
    reviewed: ReviewedQueuedInvite,
    turn: GroupRosterChangeTurn,
    progress: InviteCommitProgress,
    pending: OptimisticGroupRosterMutation.Invite,
): InviteMembersWithPlanResultFfi {
    val owner = reviewed.owner
    val refs = progress.refs
    val diagnostic = reviewed.diagnostic
    progress.adminTargets = reviewed.adminTargets.filter { admin -> refs.any { it.equals(admin, ignoreCase = true) } }
    progress.memberLabels = pending.memberLabels
    progress.absentBefore = unrosteredInviteRefs(refs).size == refs.size
    val mayAsk = origin.rosterQuestionCheck(owner)
    val admission =
        GroupPlanInviteAdmission(
            stillWanted = mayAsk,
            maySend = { origin.mayStartRosterChange(owner) },
        ) {
            origin.recheckQueuedRosterConsent(owner, mayAsk) {
                canAdministerMembersFromAuthoritativeRoster() && unrosteredInviteRefs(refs).size == refs.size
            }
        }
    checkNotNull(turn.handoffInvite())
    diagnostic.record(DmCreationPhase.CREATE, DmCreationOutcome.START)
    progress.nativeInvoked = true
    val result =
        try {
            initialAdminInviteWriter(owner.accountRef, owner.groupIdHex, refs, progress.adminTargets, admission)
                .requireAcceptedPlanInvite()
        } catch (paused: MemberChangePausedException) {
            turn.returnInvite()
            progress.nativeInvoked = false
            throw paused
        }
    progress.nativeAccepted = true
    progress.acceptance = result.inviteAcceptance()
    diagnostic.record(DmCreationPhase.CREATE, DmCreationOutcome.SUCCESS)
    diagnostic.record(DmCreationPhase.PROJECTION, DmCreationOutcome.START)
    refreshPlanInviteRoster(result, owner)
    return result
}

/** Preserves the attempted recipient set and original owner when reading back a possible acceptance. */
private suspend fun ConversationController.reconcileQueuedInviteFailure(
    reviewed: ReviewedQueuedInvite,
    progress: InviteCommitProgress,
    failure: Throwable,
): GroupRosterChangeResult {
    val owner = reviewed.owner
    if (!keepsRosterChange(owner)) return GroupRosterChangeResult(listOf(false))
    val reconcilable = canReconcileInviteReply(progress.nativeInvoked, progress.absentBefore, failure)
    val context =
        InviteFailureContext(
            owner,
            progress.refs,
            progress.adminTargets,
            progress.preExistingPlanIds,
            progress.acceptance,
            reconcilable,
            reviewed.diagnostic,
        )
    val accepted = reconcileOrFailInvite(throwable = failure, context = context)
    return GroupRosterChangeResult(listOf(accepted), authorityUncertain = reconcilable && !accepted)
}

/** Filters out requested peers who occupy a confirmed seat in the latest roster. */
private fun ConversationController.unrosteredInviteRefs(refs: List<String>): List<String> =
    refs.filterNot { ref -> members.any { it.memberIdHex.equals(ref, ignoreCase = true) } }

/** Reports an invitation stopped by a roster change or an [unread] group. Always false: nothing was sent. */
private fun ConversationController.inviteRefused(
    owner: GroupRosterQueueOwner,
    diagnostic: DmCreationAttempt,
    unread: Boolean,
): Boolean {
    diagnostic.record(DmCreationPhase.ROSTER, DmCreationOutcome.FAILURE, DmCreationFailure.UNKNOWN)
    reportRosterFailure(owner, R.string.toast_couldnt_add_members) {
        presentRosterRefusal(R.string.toast_couldnt_add_members, "GROUP_INVITE_MEMBER", unread)
    }
    return false
}
