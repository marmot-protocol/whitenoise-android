package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppInvitePlanMemberStatusFfi
import dev.ipf.marmotkit.AppInvitePlanStatusFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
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
        present = { plans, dismissedThroughMs ->
            // Profile names and npubs are read off the main thread before anything reaches composition.
            withContext(Dispatchers.Default) {
                val now = clockMillis()
                val shown = shownInvitePlans(plans, dismissedThroughMs, now)
                val failed = failedPlanMembers(shown)
                val cohort = shown.flatMap { plan -> plan.members.map { it.accountIdHex } }
                val lookup = inviteeLabelLookup(appState, failed, cohort)
                val labels =
                    failed
                        .map(::planMemberKey)
                        .zip(inviteeLabels(failed, cohort, lookup.shortKey, lookup.displayName))
                        .toMap()
                projectInvitePlans(shown, dismissedThroughMs, now) { labels[planMemberKey(it)].orEmpty() }
            }
        },
        owns = {
            appState.activeAccountRef == account &&
                groupRecovery.ownsGroupRecoveryRead(account, groupIdHex, runtimeGeneration)
        },
    )
}

/**
 * Applies an accepted plan reply. A reply that published a commit or finished its plan reads the roster again; a
 * purely queued plan published nothing, so it reserves nothing and leaves the roster as it is. A failed read never
 * turns the accepted invitation into a failure. The shared plan holder re-reads so the Members card appears at once.
 */
internal suspend fun ConversationController.publishPlanInviteResult(
    result: InviteMembersWithPlanResultFfi,
    runtimeGeneration: Int,
) {
    if (appState.runtimeGeneration != runtimeGeneration || controllerCleared || isAccountTeardownRequested()) return
    if (result.changedRoster) refreshManagementState()
    if (result.plan != null) invitePlans?.refresh()
}

/**
 * Reports an accepted invitation reply: a plan's own notice when MDK persisted one, otherwise the single-commit notice
 * with the people resolution skipped.
 */
internal suspend fun ConversationController.presentInviteResult(
    result: InviteMembersWithPlanResultFfi,
    memberLabels: Map<String, SubmittedMemberLabel>,
) {
    val notice = result.planInviteNotice(appState, memberLabels)
    if (notice == null) {
        val skipped = result.invite.memberOutcomes.skippedGroupMembersDetailFor(appState, memberLabels)
        presentInviteAccepted(skipped, result.inviteAcceptance())
        return
    }
    val account = conversationAccountRef ?: return
    appState.presentConversationTransient(account, group.groupIdHex, notice.title, notice.detail, kind = notice.kind)
}

/**
 * Which of [refs] an active plan in this group still holds as pending or in flight with the requested [admins] role.
 * After an uncertain reply these people are queued by MDK, not failed; an earlier ordinary-member plan cannot satisfy
 * an initial-admin request. When queued members are observed, the shared plan holder refreshes so Members stays fresh.
 */
internal suspend fun ConversationController.queuedInPlans(
    refs: List<String>,
    admins: List<String> = emptyList(),
): Set<String> {
    if (refs.isEmpty()) return emptySet()
    val account = conversationAccountRef ?: return emptySet()
    val adminKeys = admins.mapTo(HashSet(), ::planMemberKey)
    val plans = runCatchingCancellable { invitePlansReader(account, group.groupIdHex) }.getOrNull().orEmpty()
    val queued =
        plans
            .filter { it.status == AppInvitePlanStatusFfi.ACTIVE }
            .flatMap { it.members }
            .filter { member ->
                val stillAdding =
                    member.status == AppInvitePlanMemberStatusFfi.Pending ||
                        member.status == AppInvitePlanMemberStatusFfi.InFlight
                val key = planMemberKey(member.accountIdHex)
                stillAdding && (key !in adminKeys || member.initialAdmin)
            }.mapTo(HashSet()) { planMemberKey(it.accountIdHex) }
    val matched = refs.filterTo(HashSet()) { planMemberKey(it) in queued }
    if (matched.isNotEmpty()) invitePlans?.refresh()
    return matched
}
