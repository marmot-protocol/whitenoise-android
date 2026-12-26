package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationFailure
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.diagnostics.projectionFinished
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The invite-plan holder for this controller's account and group, or null without an account. The controller is bound
 * to one account and runtime, so Overview, Members and Add members share this holder and its dismissal state.
 */
internal fun ConversationController.createGroupInvitePlans(): GroupInvitePlans? {
    val account = conversationAccountRef ?: return null
    val groupIdHex = group.groupIdHex
    val runtimeGeneration = conversationRuntimeGeneration
    return GroupInvitePlans(
        accountRef = account,
        groupIdHex = groupIdHex,
        readPlans = { invitePlansReader(account, groupIdHex) },
        present = { plans, dismissedByPlanId ->
            // Profile names and npubs are read off the main thread before anything reaches composition.
            withContext(Dispatchers.Default) {
                val now = clockMillis()
                val shown = shownInvitePlans(plans, dismissedByPlanId, now)
                val failed = failedPlanMembers(shown)
                val cohort = shown.flatMap { plan -> plan.members.map { it.accountIdHex } }
                val lookup = inviteeLabelLookup(appState, failed, cohort, accountRef = account)
                val labels =
                    failed
                        .map(::planMemberKey)
                        .zip(inviteeLabels(failed, cohort, lookup.shortKey, lookup.displayName))
                        .toMap()
                projectInvitePlans(shown, dismissedByPlanId, now) { labels[planMemberKey(it)].orEmpty() }
            }
        },
        owns = {
            appState.activeAccountRef == account &&
                groupRecovery.ownsGroupRecoveryRead(account, groupIdHex, runtimeGeneration)
        },
        clockMillis = clockMillis,
    )
}

/**
 * Refreshes roster authority after an accepted reply that committed or finished, under the group commit lock. If the
 * chat closed or its account left view while MDK worked, replacement authority for [owner] reads the roster instead, so
 * the chat list holds the new member before the pending invite settles.
 */
internal suspend fun ConversationController.refreshPlanInviteRoster(
    result: InviteMembersWithPlanResultFfi,
    owner: GroupRosterQueueOwner,
) {
    if (!result.changedRoster || !maySendRosterChange(owner)) return
    if (!rosterAuthorityClosed) refreshManagementState()
    if (rosterAuthorityClosed) withRosterChangeAuthority(owner, refresh = true, unavailable = Unit) {}
}

/** Refreshes the plan card and finishes projection after releasing the group commit lock. */
internal suspend fun ConversationController.refreshPlanInvitePresentation(
    account: String,
    runtimeGeneration: Int,
    result: InviteMembersWithPlanResultFfi,
    diagnostic: DmCreationAttempt,
) {
    if (result.plan != null && !controllerCleared && ownsInviteNoticePublication(account, runtimeGeneration)) {
        invitePlans?.refresh()
    }
    diagnostic.projectionFinished(
        appState.runtimeGeneration == runtimeGeneration &&
            !controllerCleared &&
            !isAccountTeardownRequested(),
    )
}

/**
 * Reports an accepted invitation reply while [account] and [runtimeGeneration] still own this conversation: a plan's
 * own notice when MDK persisted one, otherwise the single-commit notice with the people resolution skipped. False when
 * they no longer own it, so nothing was shown.
 */
internal suspend fun ConversationController.presentInviteResult(
    account: String,
    runtimeGeneration: Int,
    result: InviteMembersWithPlanResultFfi,
    memberLabels: Map<String, SubmittedMemberLabel>,
): Boolean {
    if (!ownsInviteNoticePublication(account, runtimeGeneration)) return false
    val notice = result.planInviteNotice(appState, account, memberLabels)
    val skipped =
        if (notice == null) {
            result.invite.memberOutcomes.skippedGroupMembersDetailFor(appState, memberLabels, accountRef = account)
        } else {
            null
        }
    if (!ownsInviteNoticePublication(account, runtimeGeneration)) return false
    if (notice == null) {
        presentInviteAccepted(skipped, result.inviteAcceptance())
    } else {
        appState.presentConversationTransient(
            account,
            group.groupIdHex,
            notice.title,
            notice.detail,
            kind = notice.kind,
        )
    }
    return true
}

/** Captured state for reconciling or surfacing a non-cancellation invitation failure. */
internal data class InviteFailureContext(
    val owner: GroupRosterQueueOwner,
    val refs: List<String>,
    val adminTargets: List<String>,
    val preExistingPlanIds: Set<String>?,
    val acceptance: InviteAcceptance,
    val reconcilable: Boolean,
    val diagnostic: DmCreationAttempt,
)

/**
 * Reconciles an uncertain invitation reply against the authoritative roster and newly created plans, or surfaces
 * [throwable] when reconciliation is unavailable or finds no accepted commit.
 */
internal suspend fun ConversationController.reconcileOrFailInvite(
    throwable: Throwable,
    context: InviteFailureContext,
): Boolean {
    if (context.reconcilable) {
        context.diagnostic.record(DmCreationPhase.RECONCILIATION, DmCreationOutcome.START)
        val absent = reconcileInviteReply(context)
        if (absent != null) {
            context.diagnostic.record(DmCreationPhase.RECONCILIATION, DmCreationOutcome.SUCCESS)
            // The roster shows the commit. Without a native reply, acceptance stays UNCONFIRMED;
            // when MDK answered before a local failure, keep the acceptance it reported.
            val owner = context.owner
            presentReconciledInviteAccepted(
                owner.accountRef,
                conversationRuntimeGeneration,
                absent,
                context.acceptance,
            )
            return true
        }
        context.diagnostic.record(
            DmCreationPhase.RECONCILIATION,
            DmCreationOutcome.FAILURE,
            DmCreationFailure.UNKNOWN,
        )
    }
    reportRosterFailure(context.owner, R.string.toast_couldnt_add_members) {
        presentInviteFailure(throwable, context.refs)
    }
    return false
}

/**
 * Reads back an uncertain reply on this controller. If the chat closed or its account left view before that read
 * finished, replacement authority repeats it, so a commit that landed reaches the chat list and is not reported as a
 * failure.
 */
private suspend fun ConversationController.reconcileInviteReply(context: InviteFailureContext): List<String>? {
    val read: suspend ConversationController.() -> List<String>? = {
        reconcileInitialAdminInvite(context.refs, context.adminTargets, context.preExistingPlanIds)
    }
    val absent = if (rosterAuthorityClosed) null else read()
    return if (absent == null && rosterAuthorityClosed) {
        withRosterChangeAuthority(context.owner, refresh = true, unavailable = null, block = read)
    } else {
        absent
    }
}

/** Reports an uncertain-reply reconciliation result only while [account] and [runtimeGeneration] still own it. */
internal fun ConversationController.presentReconciledInviteAccepted(
    account: String,
    runtimeGeneration: Int,
    absent: List<String>,
    acceptance: InviteAcceptance,
) {
    if (!ownsInviteNoticePublication(account, runtimeGeneration)) return
    presentInviteAccepted(
        absent.missingGroupMembersDetail { appState.displayNameForAccount(account, it) },
        acceptance,
    )
}

/** Whether [account] in [runtimeGeneration] is still active and this conversation route is currently in view. */
internal fun ConversationController.ownsInviteNoticePublication(
    account: String,
    runtimeGeneration: Int,
): Boolean =
    appState.activeAccountRef == account &&
        appState.runtimeGeneration == runtimeGeneration &&
        !isAccountTeardownRequested() &&
        appState.conversationControllers.isConversationRouteOpen(account, group.groupIdHex) { !controllerCleared }

/**
 * Captures existing invite-plan IDs for this group before invoking MDK, or null if the local read failed so
 * uncertain-reply reconciliation will not treat a pre-existing plan as evidence for the new attempt.
 */
internal suspend fun ConversationController.snapshotExistingPlanIds(): Set<String>? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable { invitePlansReader(account, group.groupIdHex) }
        .getOrNull()
        ?.mapTo(HashSet()) { it.planId }
}

/**
 * Result of checking active and recent invite plans after an uncertain reply: [queued] holds requested refs still
 * pending or in flight with the matching admin role, and [settledInPlan] is true when another requested ref already
 * finished joining in a plan so the caller should re-check the roster.
 */
internal data class PlanReconciliationMatch(
    val queued: Set<String> = emptySet(),
    val settledInPlan: Boolean = false,
)

/**
 * Checks MDK's invite plans for [refs] after an uncertain reply, ignoring any plan in [excludePlanIds] that already
 * existed before this attempt (or all plans when [excludePlanIds] is null because the pre-call snapshot failed). Only
 * entries whose `initialAdmin` flag matches [admins] in both directions qualify. Refreshes the shared plan holder when
 * newly queued members are observed.
 */
internal suspend fun ConversationController.queuedInPlans(
    refs: List<String>,
    admins: List<String> = emptyList(),
    excludePlanIds: Set<String>? = emptySet(),
): PlanReconciliationMatch {
    val account =
        conversationAccountRef?.takeIf { refs.isNotEmpty() && excludePlanIds != null }
            ?: return PlanReconciliationMatch()
    val excluded = checkNotNull(excludePlanIds)
    val adminKeys = admins.mapTo(HashSet(), ::planMemberKey)
    val plans =
        runCatchingCancellable { invitePlansReader(account, group.groupIdHex) }
            .getOrNull()
            .orEmpty()
            .filterNot { it.planId in excluded }
    val queuedKeys = HashSet<String>()
    val settledKeys = HashSet<String>()
    for (plan in plans) {
        for (member in plan.members) {
            val key = planMemberKey(member.accountIdHex)
            if (member.initialAdmin != (key in adminKeys)) continue
            when (member.status) {
                AppInvitePlanMemberStatusFfi.Pending,
                AppInvitePlanMemberStatusFfi.InFlight,
                -> if (plan.status == AppInvitePlanStatusFfi.ACTIVE) queuedKeys += key
                is AppInvitePlanMemberStatusFfi.Confirmed,
                AppInvitePlanMemberStatusFfi.AlreadyMember,
                -> settledKeys += key
                is AppInvitePlanMemberStatusFfi.Failed -> Unit
            }
        }
    }
    val matched = refs.filterTo(HashSet()) { planMemberKey(it) in queuedKeys }
    if (matched.isNotEmpty()) invitePlans?.refresh()
    val settled = refs.any { ref -> ref !in matched && planMemberKey(ref) in settledKeys }
    return PlanReconciliationMatch(queued = matched, settledInPlan = settled)
}
