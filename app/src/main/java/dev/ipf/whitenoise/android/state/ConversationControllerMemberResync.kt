package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Re-sync uses the same admission as other roster changes, outside DMs, which have no admin roster to repair. */
internal fun ConversationController.canResyncMembers(): Boolean = !isDm && canAdministerMembersFromAuthoritativeRoster()

/**
 * The steps of one re-sync. [preflight] checks the member can be invited before anything is committed; [role] reads
 * whether they are an admin now, or null once they are gone; [remove] and [readd] are the ordinary remove and invite;
 * [awaitRemovalSent] waits, within a bound, until the removal no longer blocks the next change. Each step presents
 * its own failure.
 */
internal class MemberResyncSteps(
    val preflight: suspend () -> Boolean,
    val role: () -> Boolean?,
    val remove: suspend () -> Boolean,
    val awaitRemovalSent: suspend () -> Unit,
    val readd: suspend (asAdmin: Boolean) -> Boolean,
)

/** Runs [steps] in order. Nothing is committed unless the preflight passes and the member is still present. */
internal suspend fun runMemberResync(steps: MemberResyncSteps): Boolean {
    // Read the role after the network wait, so a change made meanwhile is the one restored.
    val wasAdmin = if (steps.preflight()) steps.role() else null
    if (wasAdmin == null || !steps.remove()) return false
    steps.awaitRemovalSent()
    return steps.readd(wasAdmin)
}

/**
 * Polls [pending] until it reports false, at most [attempts] times [intervalMillis] apart. A read that fails counts as
 * settled: the invitation that follows reports a commit that is still pending on its own. True once settled.
 */
internal suspend fun awaitNoPendingCommit(
    attempts: Int = RESYNC_PENDING_COMMIT_ATTEMPTS,
    intervalMillis: Long = RESYNC_PENDING_COMMIT_INTERVAL_MILLIS,
    pending: suspend () -> Boolean,
): Boolean {
    repeat(attempts) { attempt ->
        if (!runCatchingCancellable { pending() }.getOrDefault(false)) return true
        if (attempt < attempts - 1) delay(intervalMillis)
    }
    return false
}

/**
 * Puts a member whose app stopped syncing back in step by removing them and inviting them again with the same admin
 * role. Both commits are the ordinary MarmotKit remove and invite, run as one admitted action, so the member's own
 * app decides whether to accept the new invitation. A failed KeyPackage preflight stops before any commit.
 *
 * Returns true once the member is invited again. When the invitation fails after the removal, the member stays
 * removed and the notice says so.
 */
@Suppress("TooGenericExceptionCaught")
suspend fun ConversationController.resyncMember(
    member: AppGroupMemberRecordFfi,
    prewarmKeyPackages: suspend (account: String, memberIdHex: String) -> Unit = { account, memberIdHex ->
        appState.marmotIo(MarmotTraceSection.PREWARM_KEY_PACKAGES) {
            prewarmGroupMemberKeyPackages(account, listOf(memberIdHex))
        }
    },
    removalPending: suspend (account: String) -> Boolean = { account ->
        appState.marmotIo { groupPendingCommit(account, group.groupIdHex) } != null
    },
): Boolean {
    val account = conversationAccountRef
    val target = member.memberIdHex
    val isSelf = GroupProjector.isActiveAccountMember(member, conversationAccountIdHex)
    if (account == null || isSelf || !canResyncMembers()) return false
    var devicesBefore = member.deviceCount.toInt()
    return mutationPresentation.runChainIfIdle(false) {
        lastMutationError = null
        runMemberResync(
            MemberResyncSteps(
                preflight = {
                    try {
                        prewarmKeyPackages(account, target)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (throwable: Throwable) {
                        recordMutationFailure(
                            R.string.toast_couldnt_resync_member,
                            "GROUP_RESYNC_MEMBER_PREFLIGHT",
                            throwable,
                            AppText.Resource(R.string.resync_member_unchanged),
                        )
                        false
                    }
                },
                role = {
                    val current = authoritativeAdministrationTarget(target)
                    if (current == null) {
                        presentRosterChanged(R.string.toast_couldnt_resync_member)
                        null
                    } else {
                        devicesBefore = current.deviceCount.toInt()
                        isAuthoritativeAdmin(current)
                    }
                },
                remove = {
                    removeMember(member, announceRemoval = false, failureTitle = R.string.toast_couldnt_resync_member)
                },
                awaitRemovalSent = { awaitNoPendingCommit { removalPending(account) } },
                readd = { asAdmin -> readdResyncedMember(target, asAdmin, devicesBefore) },
            ),
        )
    }
}

/**
 * Invites [target] again. The member is already removed, so a roster that is not ready, which inviteMembers refuses
 * silently, and choosing to wait for the group are both reported here as a member not added back.
 */
private suspend fun ConversationController.readdResyncedMember(
    target: String,
    asAdmin: Boolean,
    devicesBefore: Int,
): Boolean {
    if (!canAdministerMembersFromAuthoritativeRoster()) {
        presentRosterChanged(R.string.toast_resync_member_not_readded)
        return false
    }
    return try {
        // Dotted: the controller's own invite, which admits the change itself, not the binding call.
        this.inviteMembers(
            listOf(target),
            initialAdminRefs = if (asAdmin) listOf(target) else emptyList(),
            presentation =
                InvitePresentation(
                    sendingNotice = { resyncSentNotice(target, devicesBefore) },
                    failureTitle = R.string.toast_resync_member_not_readded,
                ),
        )
    } catch (declined: GroupChangeDeclinedException) {
        presentInviteFailure(declined.refusal, listOf(target), R.string.toast_resync_member_not_readded)
        false
    }
}

/** Fewer devices back than before means some of them had no invitation key; the member can be re-synced later. */
private fun ConversationController.resyncSentNotice(
    target: String,
    devicesBefore: Int,
): InviteNotice {
    val devicesAfter = authoritativeAdministrationTarget(target)?.deviceCount?.toInt() ?: devicesBefore
    return if (devicesAfter in 1 until devicesBefore) {
        InviteNotice(
            AppText.Resource(R.string.toast_resync_member_partial, listOf(devicesAfter, devicesBefore)),
            TransientNoticeKind.Partial,
        )
    } else {
        InviteNotice(AppText.Resource(R.string.toast_resync_member_sending))
    }
}

private const val RESYNC_PENDING_COMMIT_ATTEMPTS = 20
private const val RESYNC_PENDING_COMMIT_INTERVAL_MILLIS = 1_500L
