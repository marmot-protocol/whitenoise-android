package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.AppInvitePlanFfi
import dev.ipf.marmotkit.AppInvitePlanMemberFailureFfi
import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.marmotkit.MemberResolutionStatusFfi
import dev.ipf.marmotkit.OversizedArtifactFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** Invites members and initial admins through MDK's durable invite plan: `(account, group, members, admins)`. */
internal typealias GroupPlanInviteWriter =
    suspend (String, String, List<String>, List<String>, GroupPlanInviteAdmission) -> InviteMembersWithPlanResultFfi

class GroupPlanInviteAdmission internal constructor(
    internal val stillWanted: () -> Boolean,
    internal val maySend: () -> Boolean = stillWanted,
    internal val recheckBeforeAcknowledgement: suspend () -> Boolean,
)

/** Reads MDK's durable invite plans for `(account, group)`, active ones first in MDK's order. */
internal typealias GroupInvitePlansReader = suspend (String, String) -> List<AppInvitePlanFfi>

/**
 * Invites [members], with [admins] as initial admins, through MDK's durable invite plan. MDK runs a small selection as
 * one commit and splits a large or mixed-limit one into batches it keeps adding after this call returns. The change
 * runs through [runGroupChange], so MDK's catching-up and undelivered refusals ask the user first.
 */
internal suspend fun WhiteNoiseAppState.inviteGroupMembersWithPlan(
    account: String,
    groupId: String,
    members: List<String>,
    admins: List<String>,
    admission: GroupPlanInviteAdmission,
): InviteMembersWithPlanResultFfi =
    runGroupChange(
        account,
        groupId,
        invite = true,
        stillWanted = admission.stillWanted,
        actionLabel = R.string.group_action_add_members,
        affectedMemberIds = members,
        initialAdminIds = admins.toSet(),
        recheckBeforeAcknowledgement = admission.recheckBeforeAcknowledgement,
    ) {
        marmotIo(MarmotTraceSection.INVITE_MEMBERS) {
            if (!isAdmittedGroupChange() && !admission.maySend()) {
                throw CancellationException("Group roster owner changed")
            }
            inviteMembersWithPlan(account, groupId, members, admins)
        }
    }

/** Reads the group's durable invite plans from MDK's local store; it never sends anything. */
internal suspend fun WhiteNoiseAppState.readGroupInvitePlans(
    account: String,
    groupId: String,
): List<AppInvitePlanFfi> = marmotIo { invitePlans(account, groupId) }

/**
 * A persisted plan means MDK accepted the selection and owns the rest of it, whatever its status. Only a reply with
 * neither a plan nor a commit is the no-commit selection failure the older single-commit path reported.
 */
internal fun InviteMembersWithPlanResultFfi.requireAcceptedPlanInvite(): InviteMembersWithPlanResultFfi {
    if (plan == null && invite.summary == null) throw groupMemberSelectionFailure(invite.memberOutcomes)
    return this
}

/**
 * The commit acceptance this reply reports. When MDK returns a summary, its disposition is authoritative (preserving
 * `COMPLETION_UNKNOWN` even on zero confirmed batches); without a summary, an active plan is queued.
 */
internal fun InviteMembersWithPlanResultFfi.inviteAcceptance(): InviteAcceptance {
    val summary = invite.summary
    if (summary != null) return summary.acceptDisposition.inviteAcceptance()
    return if (plan?.status == AppInvitePlanStatusFfi.ACTIVE) {
        InviteAcceptance.QUEUED
    } else {
        InviteAcceptance.UNCONFIRMED
    }
}

/**
 * Whether this reply published a membership commit, or finished a plan, so the roster must be read again. A plan that
 * only queued work published nothing (`published == 0u` while `ACTIVE`), so it skips an extra roster read.
 */
internal val InviteMembersWithPlanResultFfi.changedRoster: Boolean
    get() {
        val plan = plan ?: return true
        val published = invite.summary?.published ?: 0u
        return published > 0u || plan.status != AppInvitePlanStatusFfi.ACTIVE
    }

/**
 * Whether this invitation accomplished or queued work. An immediately failed persisted plan (`FAILED`) returns false
 * so failed recipients stay staged for retry instead of reporting success.
 */
internal val InviteMembersWithPlanResultFfi.succeeded: Boolean
    get() = plan?.status != AppInvitePlanStatusFfi.FAILED

/**
 * One invitee a plan could not add. [groupWideRes] is set when the reason concerns the whole group rather than this
 * person, and [missingInboxRoute] when copying inbox relay instructions can help them.
 */
internal data class InvitePlanFailure(
    val invitee: FailedInvitee,
    @StringRes val groupWideRes: Int? = null,
    val missingInboxRoute: Boolean = false,
)

/**
 * Merges the plan's failed members with the resolution skips in [outcomes], keyed by lowercase account id, so neither
 * a person MDK skipped before planning nor one a batch failed later is dropped. Plan order comes first.
 */
internal fun mergedInvitePlanFailures(
    plan: AppInvitePlanFfi?,
    outcomes: List<MemberResolutionOutcomeFfi>,
): List<InvitePlanFailure> {
    val merged = LinkedHashMap<String, InvitePlanFailure>()
    plan
        ?.members
        .orEmpty()
        .sortedBy { it.position }
        .forEach { member ->
            val status = member.status as? AppInvitePlanMemberStatusFfi.Failed ?: return@forEach
            merged.putIfAbsent(planMemberKey(member.accountIdHex), status.failure.toPlanFailure(member.accountIdHex))
        }
    outcomes
        .filter { it.status != MemberResolutionStatusFfi.SELECTED }
        .forEach { outcome ->
            merged.putIfAbsent(
                planMemberKey(outcome.accountIdHex),
                InvitePlanFailure(
                    invitee = FailedInvitee(outcome.accountIdHex, outcome.status.partialSkipReasonRes()),
                    missingInboxRoute = outcome.status == MemberResolutionStatusFfi.MISSING_INBOX_ROUTE,
                ),
            )
        }
    return merged.values.toList()
}

/** The group-wide reason every failure shares, or null when any of them is about the person. */
@StringRes
internal fun List<InvitePlanFailure>.sharedGroupWideRes(): Int? =
    takeIf { it.isNotEmpty() && it.all { failure -> failure.groupWideRes != null } }
        ?.map { it.groupWideRes }
        ?.distinct()
        ?.singleOrNull()

/** Lowercase, trimmed account id used to join plan members, resolution outcomes and roster rows. */
internal fun planMemberKey(accountIdHex: String): String = accountIdHex.trim().lowercase(Locale.ROOT)

/** Maps MDK's typed member failure to the per-person reason, flagging group-wide and inbox-relay causes. */
internal fun AppInvitePlanMemberFailureFfi.toPlanFailure(accountIdHex: String): InvitePlanFailure =
    when (this) {
        AppInvitePlanMemberFailureFfi.NotGroupAdmin ->
            InvitePlanFailure(
                FailedInvitee(accountIdHex, R.string.group_invite_plan_failed_not_admin),
                groupWideRes = R.string.group_invite_plan_group_not_admin,
            )
        AppInvitePlanMemberFailureFfi.GroupTerminal,
        AppInvitePlanMemberFailureFfi.GroupUnavailable,
        ->
            InvitePlanFailure(
                FailedInvitee(accountIdHex, R.string.group_invite_plan_failed_group_unavailable),
                groupWideRes = R.string.group_invite_plan_group_unavailable,
            )
        AppInvitePlanMemberFailureFfi.MissingInboxRoute ->
            InvitePlanFailure(
                FailedInvitee(accountIdHex, R.string.group_member_skipped_no_inbox),
                missingInboxRoute = true,
            )
        else -> InvitePlanFailure(FailedInvitee(accountIdHex, personalReasonRes()))
    }

/** The reason line for a failure that concerns only this person. */
@StringRes
private fun AppInvitePlanMemberFailureFfi.personalReasonRes(): Int =
    when (this) {
        AppInvitePlanMemberFailureFfi.ObsoleteKeyPackage,
        AppInvitePlanMemberFailureFfi.IncompatibleKeyPackage,
        AppInvitePlanMemberFailureFfi.MissingRequiredCapabilities,
        -> R.string.group_member_skipped_update_needed
        AppInvitePlanMemberFailureFfi.DirectoryLookupIncomplete -> R.string.group_member_skipped_lookup_incomplete
        is AppInvitePlanMemberFailureFfi.EventTooLarge ->
            if (artifact == OversizedArtifactFfi.WELCOME) {
                R.string.group_invite_plan_failed_welcome_too_large
            } else {
                R.string.group_invite_plan_failed_event_too_large
            }
        AppInvitePlanMemberFailureFfi.NoUsableRelay -> R.string.group_invite_plan_failed_no_relay
        AppInvitePlanMemberFailureFfi.BlobUploadFailed -> R.string.group_invite_plan_failed_upload
        AppInvitePlanMemberFailureFfi.StageFailed -> R.string.group_invite_plan_failed_prepare
        AppInvitePlanMemberFailureFfi.MissingKeyPackage,
        AppInvitePlanMemberFailureFfi.InvalidKeyPackage,
        AppInvitePlanMemberFailureFfi.MissingInboxRoute,
        AppInvitePlanMemberFailureFfi.NotGroupAdmin,
        AppInvitePlanMemberFailureFfi.GroupTerminal,
        AppInvitePlanMemberFailureFfi.GroupUnavailable,
        -> R.string.group_member_skipped_not_ready
    }

/** A notice for one invitation reply: [title] with an optional [detail], shown as [kind]. */
internal data class InviteNotice(
    @StringRes val title: Int,
    val detail: AppText? = null,
    val kind: TransientNoticeKind = TransientNoticeKind.Information,
)

/**
 * The concise one-line notice for a reply that persisted a plan. A single failure names the person and reason;
 * multiple failures report the count (or one shared group-wide line) while the Members card lists each person.
 * Nothing here says an invitation was delivered: MDK reports each Welcome's delivery separately.
 */
internal suspend fun InviteMembersWithPlanResultFfi.planInviteNotice(
    appState: WhiteNoiseAppState,
    accountRef: String,
    submittedLabels: Map<String, SubmittedMemberLabel>,
): InviteNotice? {
    val plan = plan ?: return null
    val failures = mergedInvitePlanFailures(plan, invite.memberOutcomes)
    val failureDetail =
        when {
            failures.isEmpty() -> null
            failures.sharedGroupWideRes() != null -> AppText.Resource(checkNotNull(failures.sharedGroupWideRes()))
            failures.size == 1 ->
                failures.map { it.invitee }.failedInviteesDetailFor(
                    appState,
                    cohort = plan.members.map { it.accountIdHex } + invite.memberOutcomes.map { it.accountIdHex },
                    submittedLabels = submittedLabels,
                    accountRef = accountRef,
                )
            else -> AppText.Resource(R.string.group_members_not_added_count, listOf(failures.size))
        }
    val running = planRunningTitle(plan)
    return when {
        failureDetail != null -> {
            val anyAccepted = plan.members.any { it.status !is AppInvitePlanMemberStatusFfi.Failed }
            val title = if (anyAccepted) R.string.toast_some_members_not_added else R.string.toast_couldnt_add_members
            InviteNotice(title, failureDetail, TransientNoticeKind.Partial)
        }
        running != null -> InviteNotice(running)
        plan.status == AppInvitePlanStatusFfi.COMPLETED && invite.summary == null ->
            InviteNotice(R.string.toast_members_already_in_group)
        else -> {
            val acceptance = inviteAcceptance()
            InviteNotice(acceptance.singleInviteTitle(), kind = acceptance.noticeKind())
        }
    }
}

/**
 * For a plan still running: unconfirmed when held uncertain, queued when nothing is published yet, otherwise adding in
 * batches (MDK sets `ACCEPTED_PENDING` whenever batches remain, even after confirming batch 1).
 */
@StringRes
private fun InviteMembersWithPlanResultFfi.planRunningTitle(plan: AppInvitePlanFfi): Int? =
    when {
        plan.status != AppInvitePlanStatusFfi.ACTIVE -> null
        inviteAcceptance() == InviteAcceptance.UNCONFIRMED -> R.string.toast_invitation_unconfirmed
        (invite.summary?.published ?: 0u) == 0u -> R.string.toast_invitation_queued
        else -> R.string.toast_invitation_batch_in_progress
    }
