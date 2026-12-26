package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicReference

private const val REMOVE_SELECTED_OPERATION = "GROUP_REMOVE_MEMBERS"

/** How a removal of several people ended, by native's reply first and the member list second. */
private sealed interface SelectedRemovalOutcome {
    /** The admin chose to wait, so nobody was removed and there is nothing to report. */
    data object Declined : SelectedRemovalOutcome

    /**
     * MDK accepted the change for background delivery ([SendAcceptDispositionFfi.ACCEPTED_PENDING]). Quiet out of view.
     */
    data object StillSending : SelectedRemovalOutcome

    /**
     * MDK returned [SendAcceptDispositionFfi.COMPLETION_UNKNOWN] or its reply was lost after everyone left the list.
     * In view it shows the pending-delivery notice; out of view it reports a hidden failure so the user checks the
     * group.
     */
    data object Unknown : SelectedRemovalOutcome

    /**
     * [remaining] of the selected people are still in the group, or null when the list could not be read again.
     * [failure] is what native reported, and [stillAdmin] whether the account may still remove members. With
     * [authorityUncertain] no read settled this change, so the next one reads the group first.
     */
    data class Settled(
        val remaining: List<String>?,
        val stillAdmin: Boolean = true,
        val failure: Throwable? = null,
        val authorityUncertain: Boolean = false,
    ) : SelectedRemovalOutcome
}

/** What native's answer says about the selected people. */
private enum class SelectedRemovalReply {
    /** Everyone is off the list, by a published change or because nobody was left to send. */
    REMOVED,

    /** MDK accepted the change for background delivery ([SendAcceptDispositionFfi.ACCEPTED_PENDING]). */
    PENDING,

    /** MDK returned [SendAcceptDispositionFfi.COMPLETION_UNKNOWN], so completion must be checked by the user. */
    UNKNOWN,

    /** Nothing is established yet, so the member list decides. */
    OPEN,
}

/** One native attempt: its [reply], whom native was last handed in [sent], and the [failure] that ended it. */
private data class SelectedRemovalCall(
    val reply: SelectedRemovalReply = SelectedRemovalReply.OPEN,
    val sent: List<String> = emptyList(),
    val failure: Throwable? = null,
) {
    /**
     * Whether MDK may have taken the change although its reply was lost. It refuses a missing member before it takes
     * anything, and a roster that changed during the device question stops the call before it is made again.
     */
    val replyLost: Boolean
        get() = !nothingSent && failure != null && failure !is MarmotKitException.MemberNotInGroup

    /** Whether MDK certainly has no change: it was never asked, or the group question stopped the call it had held. */
    val nothingSent: Boolean
        get() = sent.isEmpty() || failure is QueuedRosterChangedException

    /** Whether MDK refused the whole call because one sent member had already left before committing anything. */
    val refusedMissingMember: Boolean
        get() = sent.isNotEmpty() && failure is MarmotKitException.MemberNotInGroup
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
 * on their own after the confirmation. A removal that no relay has confirmed yet returns false.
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
    val outcome = AtomicReference<SelectedRemovalOutcome?>(null)
    val removed =
        submitRosterChange(owner, change, onAdmitted) { _, _ ->
            optimisticGroupRosterMutation.track(change) {
                removeTogether(owner, selected).also(outcome::set).queueResult()
            }
        }
    // Reported after the entry settles, so the people it names are back in the list. A dropped entry has no outcome.
    outcome.get()?.let { result ->
        when (result) {
            SelectedRemovalOutcome.Declined -> Unit
            SelectedRemovalOutcome.StillSending ->
                if (ownsRosterChange(owner)) presentSelectedRemoval(owner, selected, result)
            SelectedRemovalOutcome.Unknown ->
                reportRosterFailure(owner, R.string.toast_couldnt_remove_member) {
                    presentSelectedRemoval(owner, selected, result)
                }
            is SelectedRemovalOutcome.Settled ->
                if (result.remaining?.isEmpty() == true) {
                    if (ownsRosterChange(owner)) presentSelectedRemoval(owner, selected, result)
                } else {
                    reportRosterFailure(owner, R.string.toast_couldnt_remove_member) {
                        presentSelectedRemoval(owner, selected, result)
                    }
                }
        }
    }
    return removed
}

/** One entry settles as one result. While it is unresolved or unread, the next change reads the member list first. */
private fun SelectedRemovalOutcome.queueResult(): GroupRosterChangeResult =
    when (this) {
        SelectedRemovalOutcome.Declined -> GroupRosterChangeResult(listOf(false))
        SelectedRemovalOutcome.StillSending, SelectedRemovalOutcome.Unknown ->
            GroupRosterChangeResult(listOf(false), authorityUncertain = true)
        is SelectedRemovalOutcome.Settled ->
            GroupRosterChangeResult(listOf(remaining?.isEmpty() == true), authorityUncertain)
    }

/** Holds the group's commit lock from the fresh read of rights and members to the result of the change. */
private suspend fun ConversationController.removeTogether(
    owner: GroupRosterQueueOwner,
    selected: List<String>,
): SelectedRemovalOutcome =
    appState.withMemberChangeLock(owner.accountRef, owner.groupIdHex) {
        if (!maySendRosterChange(owner)) return@withMemberChangeLock SelectedRemovalOutcome.Declined
        try {
            attemptSelectedRemoval(owner, selected)
        } catch (declined: GroupChangeDeclinedException) {
            reportUnconsentedRosterChange(owner, R.string.toast_couldnt_remove_member, declined)
            SelectedRemovalOutcome.Declined
        }
    }

/**
 * Sends whoever of [selected] is still a member, then reads the member list again unless native confirmed that
 * everyone is gone. MDK refuses the whole list before committing anything when one of them has just left, so that
 * refusal is followed by a call without them. Each such call is strictly shorter than the one MDK refused. No other
 * failure is ever sent again, and neither is a change that MDK took. Such a change is still being sent whatever the
 * list then shows, and so is one whose reply was lost when everyone is already off the list.
 */
private suspend fun ConversationController.attemptSelectedRemoval(
    owner: GroupRosterQueueOwner,
    selected: List<String>,
): SelectedRemovalOutcome {
    val unread = QueuedRosterChangedException(unread = true)
    val call =
        runCatchingCancellable {
            withStartingRosterAuthority(owner, refresh = true) {
                sendSelectedRemoval(this@attemptSelectedRemoval, owner, selected)
            } ?: SelectedRemovalCall(failure = unread)
        }.getOrElse { SelectedRemovalCall(failure = it) }
    if (call.reply == SelectedRemovalReply.REMOVED) return SelectedRemovalOutcome.Settled(emptyList())
    val read: suspend ConversationController.() -> SelectedRemovalReadBack = {
        SelectedRemovalReadBack(stillInGroup(selected), canAdministerMembersFromAuthoritativeRoster())
    }
    // A group that could not be read before sending has already used up its reads, so it is not read again here.
    val readBack =
        when {
            (call.failure as? QueuedRosterChangedException)?.unread == true -> null
            call.refusedMissingMember ->
                // MDK refused the whole list before changing anything, so a teardown interrupting readback pauses
                // instead of dropping the confirmed selection.
                withStartingRosterAuthority(owner, refresh = true, block = read)
            else -> withRosterChangeAuthority<SelectedRemovalReadBack?>(owner, true, null, block = read)
        }
    return when {
        call.reply == SelectedRemovalReply.PENDING -> SelectedRemovalOutcome.StillSending
        call.reply == SelectedRemovalReply.UNKNOWN -> SelectedRemovalOutcome.Unknown
        // When nothing was sent nobody was removed, but only a read can make the next change certain.
        readBack == null ->
            SelectedRemovalOutcome.Settled(
                remaining = selected.takeIf { call.nothingSent },
                failure = call.failure,
                authorityUncertain = true,
            )
        call.refusedMissingMember && readBack.remaining.size in 1..<call.sent.size ->
            attemptSelectedRemoval(owner, readBack.remaining)
        call.replyLost && readBack.remaining.isEmpty() -> SelectedRemovalOutcome.Unknown
        else -> SelectedRemovalOutcome.Settled(readBack.remaining, readBack.stillAdmin, call.failure)
    }
}

/**
 * Makes the native call with the current members of [selected] and nobody else. Its reply is
 * [SelectedRemovalReply.REMOVED] only when a published change, or the list itself when there was nobody to send, shows
 * them all gone. A question about the devices covers the same people, and leaving while it is open drops them from the
 * retry.
 */
private suspend fun ConversationController.sendSelectedRemoval(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    selected: List<String>,
): SelectedRemovalCall {
    val reviewed = removableFrom(selected)
    if (reviewed.isEmpty()) return SelectedRemovalCall(replyFromList(selected))
    // The question's recheck and the native call run apart from each other, so both hand over their people here.
    val targets = AtomicReference(reviewed)
    val sent = AtomicReference(emptyList<String>())
    val mayAsk = origin.rosterQuestionCheck(owner)
    return runCatchingCancellable {
        val result =
            appState.runGroupChange(
                owner.accountRef,
                owner.groupIdHex,
                stillWanted = mayAsk,
                actionLabel = R.string.remove_member,
                affectedMemberIds = reviewed,
                recheckBeforeAcknowledgement = {
                    origin.recheckQueuedRosterConsent(owner, mayAsk) {
                        targets.updateAndGet { removableFrom(it) }.isNotEmpty()
                    }
                },
            ) {
                appState.marmotIo(MarmotTraceSection.REMOVE_MEMBERS) {
                    if (!isAdmittedGroupChange() &&
                        (this !== conversationMarmot || !origin.mayStartRosterChange(owner))
                    ) {
                        throw CancellationException("Group roster owner changed")
                    }
                    sent.set(targets.get())
                    removeMembersDetailed(owner.accountRef, owner.groupIdHex, sent.get())
                }
            }
        replyFromResult(origin, owner, selected, result)
    }.fold({ SelectedRemovalCall(it, sent.get()) }, { SelectedRemovalCall(sent = sent.get(), failure = it) })
}

/** A change that MDK took without publishing it is kept; published changes follow the list or teardown acceptance. */
private fun ConversationController.replyFromResult(
    origin: ConversationController,
    owner: GroupRosterQueueOwner,
    selected: List<String>,
    result: GroupMutationResultFfi,
): SelectedRemovalReply {
    val applied = origin.maySendRosterChange(owner) && applyMutationDetails(owner.accountRef, result.details)
    return when (result.summary.acceptDisposition) {
        SendAcceptDispositionFfi.ACCEPTED_PENDING -> SelectedRemovalReply.PENDING
        SendAcceptDispositionFfi.COMPLETION_UNKNOWN -> SelectedRemovalReply.UNKNOWN
        SendAcceptDispositionFfi.PUBLISHED ->
            when {
                applied -> replyFromList(selected)
                !origin.maySendRosterChange(owner) -> SelectedRemovalReply.REMOVED
                else -> SelectedRemovalReply.OPEN
            }
    }
}

/** Whether the current member list already shows everyone in [selected] gone. */
private fun ConversationController.replyFromList(selected: List<String>): SelectedRemovalReply =
    if (stillInGroup(selected).isEmpty()) SelectedRemovalReply.REMOVED else SelectedRemovalReply.OPEN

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

/** The one message of a removal: how many are gone, that it is still being sent, or who is not removed and why. */
private fun ConversationController.presentSelectedRemoval(
    owner: GroupRosterQueueOwner,
    selected: List<String>,
    outcome: SelectedRemovalOutcome,
) {
    when (outcome) {
        SelectedRemovalOutcome.Declined -> Unit
        SelectedRemovalOutcome.StillSending, SelectedRemovalOutcome.Unknown ->
            // The same words as the notice in Chat info, without an action: MDK sends the change again by itself.
            appState.presentConversationTransient(
                owner.accountRef,
                owner.groupIdHex,
                R.string.group_pending_commit_sending_title,
                AppText.Resource(R.string.group_pending_commit_sending_body),
                TransientNoticeKind.Information,
            )
        is SelectedRemovalOutcome.Settled -> presentSettledRemoval(selected, outcome)
    }
}

/** Reports a removal that is over: how many people are gone, or who is still in the group and why. */
private fun ConversationController.presentSettledRemoval(
    selected: List<String>,
    outcome: SelectedRemovalOutcome.Settled,
) {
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
            (outcome.failure as? QueuedRosterChangedException)?.unread == false -> R.string.toast_group_roster_changed
            outcome.failure != null -> R.string.error_try_again
            else -> R.string.toast_group_roster_changed
        }
    val failure = outcome.failure
    if (reason == R.string.error_try_again && failure != null) {
        appState.presentFailure(title, REMOVE_SELECTED_OPERATION, failure, AppText.Resource(reason))
    } else {
        appState.presentText(title, AppText.Resource(reason))
    }
}
