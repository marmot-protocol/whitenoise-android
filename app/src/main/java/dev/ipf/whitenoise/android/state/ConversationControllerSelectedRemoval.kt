package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException

private const val REMOVE_SELECTED_OPERATION = "GROUP_REMOVE_MEMBERS"

/** What the member list says once a removal of several people has finished. */
private sealed interface SelectedRemovalOutcome {
    /** The admin chose to wait, so nobody was removed and there is nothing to report. */
    data object Declined : SelectedRemovalOutcome

    /**
     * [remaining] of the selected people are still in the group, or null when the list could not be read again.
     * [failure] is what native reported, and [stillAdmin] whether the account may still remove members.
     */
    data class Settled(
        val remaining: List<String>?,
        val stillAdmin: Boolean = true,
        val failure: Throwable? = null,
    ) : SelectedRemovalOutcome
}

/** The selected people still in the group and the account's rights, from one fresh read. */
private data class SelectedRemovalReadBack(
    val remaining: List<String>,
    val stillAdmin: Boolean,
)

/**
 * Removes everyone in [memberIds] after one confirmation: one queue entry, one native call and one message. The
 * account's own id is never sent. [onAdmitted] runs once the queue holds the change, so a refused one leaves the
 * caller's selection alone. Returns true when none of them is in the group any more, which includes anyone who left
 * on their own after the confirmation.
 */
internal suspend fun ConversationController.removeSelectedMembers(
    memberIds: List<String>,
    onAdmitted: () -> Unit = {},
): Boolean {
    val selected =
        memberIds
            .distinctBy(String::lowercase)
            .filterNot { it.equals(conversationAccountIdHex, ignoreCase = true) }
    if (selected.isEmpty()) return false
    val owner = rosterAdmissionOwner(R.string.toast_couldnt_remove_member) ?: return false
    val change = OptimisticGroupRosterMutation.RemoveSelected(selected)
    var outcome: SelectedRemovalOutcome? = null
    val removed =
        submitRosterChange(owner, change, onAdmitted) { _, _ ->
            optimisticGroupRosterMutation.track(change) {
                removeTogether(owner, selected).let {
                    outcome = it
                    it.queueResult()
                }
            }
        }
    // Reported after the entry settles, so the people it names are back in the list. A dropped entry has no outcome.
    outcome?.takeIf { ownsRosterChange(owner) }?.let { presentSelectedRemoval(selected, it) }
    return removed
}

/** One entry settles as one result. An unread member list makes the next change read it again first. */
private fun SelectedRemovalOutcome.queueResult(): GroupRosterChangeResult {
    val remaining = (this as? SelectedRemovalOutcome.Settled)?.let { it.remaining ?: return uncertainRemoval() }
    return GroupRosterChangeResult(listOf(remaining?.isEmpty() == true))
}

/** Nobody is confirmed as removed until a later read says so. */
private fun uncertainRemoval() = GroupRosterChangeResult(listOf(false), authorityUncertain = true)

/** Holds the group's commit lock from the fresh read of rights and members to the result of the change. */
private suspend fun ConversationController.removeTogether(
    owner: GroupRosterQueueOwner,
    selected: List<String>,
): SelectedRemovalOutcome =
    appState.withGroupCommitLock(owner.accountRef, owner.groupIdHex) {
        try {
            attemptSelectedRemoval(owner, selected)
        } catch (_: GroupChangeDeclinedException) {
            SelectedRemovalOutcome.Declined
        }
    }

/**
 * Sends whoever of [selected] is still a member, then reads the member list again unless native confirmed that
 * everyone is gone. MDK refuses the whole list before committing anything when one of them has just left, so that
 * refusal is followed by a call without them. Each such call is strictly shorter than the one MDK refused, and no
 * other failure is ever sent again.
 */
private suspend fun ConversationController.attemptSelectedRemoval(
    owner: GroupRosterQueueOwner,
    selected: List<String>,
): SelectedRemovalOutcome.Settled {
    var sent = emptyList<String>()
    val reply =
        runCatchingCancellable {
            withRosterChangeAuthority(owner, refresh = true, unavailable = false, retrySuperseded = true) {
                sendSelectedRemoval(this@attemptSelectedRemoval, owner, selected) { sent = it }
            }
        }
    if (reply.getOrDefault(false)) return SelectedRemovalOutcome.Settled(emptyList())
    val failure = reply.exceptionOrNull()
    val readBack =
        withRosterChangeAuthority<SelectedRemovalReadBack?>(owner, true, null, retrySuperseded = true) {
            SelectedRemovalReadBack(stillInGroup(selected), canAdministerMembersFromAuthoritativeRoster())
        }
    return when {
        // Nothing was sent, so an unreadable list leaves nothing in doubt.
        readBack == null -> SelectedRemovalOutcome.Settled(selected.takeIf { sent.isEmpty() }, failure = failure)
        failure is MarmotKitException.MemberNotInGroup && readBack.remaining.size in 1..<sent.size ->
            attemptSelectedRemoval(owner, readBack.remaining)
        else -> SelectedRemovalOutcome.Settled(readBack.remaining, readBack.stillAdmin, failure)
    }
}

/**
 * Makes the native call with the current members of [selected] and nobody else, reporting them to [onSend] first.
 * Returns true only when a confirmed reply, or the list itself when there was nobody to send, shows them all gone.
 * A question about the devices covers the same people, and leaving while it is open drops them from the retry.
 */
private suspend fun ConversationController.sendSelectedRemoval(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    selected: List<String>,
    onSend: (List<String>) -> Unit,
): Boolean {
    var targets = removableFrom(selected)
    if (targets.isEmpty()) return stillInGroup(selected).isEmpty()
    val result =
        appState.runGroupChange(
            owner.accountRef,
            owner.groupIdHex,
            stillWanted = { origin.ownsRosterChange(owner) },
            actionLabel = R.string.remove_member,
            affectedMemberIds = targets,
            recheckBeforeAcknowledgement = {
                origin.recheckQueuedRosterConsent(owner) {
                    targets = removableFrom(targets)
                    targets.isNotEmpty()
                }
            },
        ) {
            appState.marmotIo(MarmotTraceSection.REMOVE_MEMBERS) {
                if (!isAdmittedGroupChange() && (this !== conversationMarmot || !origin.ownsRosterChange(owner))) {
                    throw CancellationException("Group roster owner changed")
                }
                onSend(targets)
                removeMembersDetailed(owner.accountRef, owner.groupIdHex, targets)
            }
        }
    return origin.ownsRosterChange(owner) &&
        applyMutationDetails(owner.accountRef, result.details) &&
        result.summary.acceptDisposition != SendAcceptDispositionFfi.COMPLETION_UNKNOWN &&
        stillInGroup(selected).isEmpty()
}

/** Who of [selected] this account may remove right now: nobody without admin rights, and never the account itself. */
private fun ConversationController.removableFrom(selected: List<String>): List<String> =
    selected.filter { id ->
        val member = authoritativeAdministrationTarget(id)
        member != null && !GroupProjector.isActiveAccountMember(member, conversationAccountIdHex)
    }

/** Who of [selected] the member list still holds, whatever the account's rights are. */
private fun ConversationController.stillInGroup(selected: List<String>): List<String> {
    val present = members.mapTo(HashSet()) { it.memberIdHex.lowercase() }
    return selected.filter { it.lowercase() in present }
}

/** The one message of a finished removal: how many are gone, or who is not and why. */
private fun ConversationController.presentSelectedRemoval(
    selected: List<String>,
    outcome: SelectedRemovalOutcome,
) {
    if (outcome !is SelectedRemovalOutcome.Settled) return
    val remaining = outcome.remaining ?: selected
    if (remaining.isEmpty()) {
        presentConversationTransient(AppText.Plural(R.plurals.toast_members_removed, selected.size))
        return
    }
    val title =
        AppText.Resource(R.string.toast_couldnt_remove_people, listOf(namedPeople(remaining, appState::displayName)))
    val reason =
        when {
            outcome.remaining == null -> R.string.toast_group_member_change_unconfirmed
            !outcome.stillAdmin -> R.string.group_change_reason_not_admin
            outcome.failure != null && outcome.failure !is QueuedRosterChangedException -> R.string.error_try_again
            else -> R.string.toast_group_roster_changed
        }
    val failure = outcome.failure
    if (reason == R.string.error_try_again && failure != null) {
        appState.presentFailure(title, REMOVE_SELECTED_OPERATION, failure, AppText.Resource(reason))
    } else {
        appState.presentText(title, AppText.Resource(reason))
    }
}
