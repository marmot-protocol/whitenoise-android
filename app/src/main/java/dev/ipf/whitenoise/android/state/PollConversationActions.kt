package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.conversation.PollDraft
import dev.ipf.whitenoise.android.ui.conversation.ValidatedPollDraft
import dev.ipf.whitenoise.android.ui.conversation.isPrivateKey
import dev.ipf.whitenoise.android.ui.conversation.pollDeadlineReached
import dev.ipf.whitenoise.android.ui.conversation.validatePollDeadlineSelection
import dev.ipf.whitenoise.android.ui.conversation.validatePollDraft
import kotlinx.coroutines.CancellationException

internal const val MAX_POLL_OPTIONS = 10
internal const val POLL_FIVE_MINUTES_SECONDS = 5L * 60L
internal const val POLL_HOUR_SECONDS = 60L * 60L
internal const val POLL_DAY_SECONDS = 24L * POLL_HOUR_SECONDS
internal const val POLL_WEEK_SECONDS = 7L * POLL_DAY_SECONDS
internal const val MAX_POLL_DEADLINE_SECONDS = 30L * POLL_DAY_SECONDS
private const val POLL_MILLIS_PER_SECOND = 1_000L

/** Computes MDK's Unix-second deadline at send time, so an open draft does not shorten the poll. */
internal fun pollDeadlineEpochSeconds(
    durationSeconds: Long?,
    nowMillis: Long,
): ULong? {
    if (durationSeconds == null) return null
    require(durationSeconds in 1..MAX_POLL_DEADLINE_SECONDS)
    return (nowMillis / POLL_MILLIS_PER_SECOND + durationSeconds).toULong()
}

/**
 * Checks [draft] and shows it in the group as a Pending poll, as a reply to [reply]'s message when one is selected.
 * Returns the send still to run, which reports whether the poll was or may be sent, or null when nothing was shown
 * and the draft must stay open. A private key in the question or an option, and a reply to a message that hasn't been
 * sent yet, are refused with a notice. A poll that certainly was not sent leaves [draft] in this chat's unsent
 * polls, so Create poll opens it again, unless its account signed out meanwhile. One whose delivery is unknown never
 * does, because MDK may still send it.
 */
internal fun ConversationController.startPoll(
    draft: PollDraft,
    reply: ReplySnapshot,
): (suspend () -> Boolean)? {
    val account = boundAccountRef?.takeIf { maySendPoll() }
    val poll = validatePollDraft(draft.question, draft.options)
    val deadline = validatePollDeadlineSelection(draft.deadline)
    if (account != null && poll.issue?.isPrivateKey == true) appState.present(R.string.send_private_key_blocked)
    if (account == null || poll.issue != null || deadline.issue != null) return null
    val pollType = if (draft.multiple) PollTypeFfi.MULTIPLE_CHOICE else PollTypeFfi.SINGLE_CHOICE
    val shown = pendingPollProjection(poll, pollType, pollDeadlineEpochSeconds(deadline.durationSeconds, clockMillis()))
    val send =
        showTaggedSend(account, reply, shown) {
            it.copy(plaintext = poll.question, kind = MessageProjector.KindPoll)
        }
    return send?.let { pending ->
        // Registered with the row, so a sign-out or wipe before the submission ends forgets both.
        val polls = retainedPollVotes().also { it.startPosting(pending.token) }
        suspend {
            postPoll(polls, pending, draft) {
                // MDK's deadline counts from the submission, so waiting for the lock does not shorten the poll.
                val endsAt = pollDeadlineEpochSeconds(deadline.durationSeconds, clockMillis())
                val group = it.record.groupIdHex
                submitTaggedPoll(it.account, group, poll.question, poll.options, pollType, endsAt, it.tags, it.token)
            }
        }
    }
}

/**
 * Submits [pending] and keeps [draft] when it certainly was not sent. [polls] is the state the poll was registered
 * in, which a sign-out or wipe empties, so a send that ends later neither fills it again nor shows a notice.
 */
private suspend fun ConversationController.postPoll(
    polls: ConversationPollVotes,
    pending: TaggedPendingSend,
    draft: PollDraft,
    submit: suspend MarmotInterface.(TaggedPendingSend) -> LocalSendAcceptanceFfi,
): Boolean =
    try {
        submitTaggedSend(
            pending,
            maySend = ::maySendPoll,
            onNotSent = { failure ->
                val kept = polls.finishPosting(pending.token, unsent = draft)
                if (kept && failure !is CancellationException) {
                    val detail = AppText.Resource(R.string.poll_create_failed_kept)
                    appState.presentFailure(R.string.poll_create_failed, "POLL_CREATE", failure, detail)
                }
            },
            submit = submit,
        )
    } finally {
        polls.finishPosting(pending.token)
    }

/** Only a group the user may send to takes a poll. */
private fun ConversationController.maySendPoll(): Boolean = canSendWithSeededMembership && !isDirectConversation

/** The poll a pending row draws: its options have no votes, and only their place as id until MDK assigns real ones. */
private fun ConversationController.pendingPollProjection(
    poll: ValidatedPollDraft,
    pollType: PollTypeFfi,
    endsAt: ULong?,
) = PollProjectionFfi(
    question = poll.question,
    options = poll.options.mapIndexed { index, label -> PollOptionResultFfi(index.toString(), label, 0uL) },
    pollType = pollType,
    participants = 0uL,
    localSelection = emptyList(),
    creator = conversationAccountIdHex.orEmpty(),
    endsAt = endsAt,
    open = true,
)

/** Commits one replacement before [endsAt] and reports rejection to the caller that owns the latest vote intent. */
internal suspend fun ConversationController.submitPollSelection(
    pollEventId: String,
    optionIds: List<String>,
    endsAt: ULong?,
    stillWanted: () -> Boolean = { true },
): Result<SendAcceptDispositionFfi?> {
    val account = boundAccountRef ?: return Result.success(null)
    val groupId = group.groupIdHex
    val startedAt = SystemClock.elapsedRealtime()
    val result =
        runCatchingCancellable {
            val summary =
                appState.withGroupCommitLock(account, groupId) {
                    if (!stillWanted() || !mayCommitPollSelection(pollEventId, endsAt)) return@withGroupCommitLock null
                    appState.marmotIo {
                        if (this !== conversationMarmot) return@marmotIo null
                        if (optionIds.isEmpty()) {
                            withdrawPollVote(account, groupId, pollEventId)
                        } else {
                            castPollVote(account, groupId, pollEventId, optionIds)
                        }
                    }
                }
            summary?.acceptDisposition
        }
    val outcome = result.getOrNull()?.name ?: if (result.isFailure) "failed" else "skipped"
    Log.i(
        "WNPolls",
        "event=vote_result outcome=$outcome " +
            "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} option_count=${optionIds.size}",
    )
    return result
}

/** Revalidates the captured vote after lock contention, even when its original row or chat has closed. */
private fun ConversationController.mayCommitPollSelection(
    pollEventId: String,
    endsAt: ULong?,
): Boolean {
    if (conversationRuntimeGeneration != appState.runtimeGeneration || isAccountTeardownRequested()) return false
    if (pollEventId.isBlank() || pollDeadlineReached(endsAt, clockMillis())) return false
    val latest = appState.conversationControllers.newestMatching(boundAccountRef, group.groupIdHex) ?: this
    val maySend = latest.canSendWithSeededMembership && !latest.group.pendingConfirmation
    return maySend && !latest.isRetainedRowGone(pollEventId)
}

/** Reports a terminal vote failure with the native reason filtered for support. */
internal fun ConversationController.presentPollVoteFailure(throwable: Throwable) {
    appState.presentFailure(R.string.poll_vote_failed, "POLL_VOTE", throwable.withPollVoteFailureAttribution())
}

/** The running votes shared by every controller for this account and group. */
internal fun ConversationController.retainedPollVotes(): ConversationPollVotes =
    appState.retainedConversationStates.pollVotes(boundAccountRef, group.groupIdHex)

/**
 * Reads one page of MDK's per-voter results for [pollEventId] off the main thread. It throws when no
 * account is bound, so the pager shows its failure state instead of an empty poll.
 */
internal suspend fun ConversationController.pollVotesPage(
    pollEventId: String,
    afterVotedAt: ULong?,
    afterVoterAccountIdHex: String?,
    limit: UInt,
): PollVotePageFfi {
    val account = checkNotNull(boundAccountRef) { "no account bound" }
    return appState.marmotIo {
        pollVotes(account, group.groupIdHex, pollEventId, afterVotedAt, afterVoterAccountIdHex, limit)
    }
}
