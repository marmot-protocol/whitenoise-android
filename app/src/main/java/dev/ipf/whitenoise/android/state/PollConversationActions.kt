package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.OutgoingSecretDetector
import dev.ipf.whitenoise.android.ui.conversation.pollDeadlineReached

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

/** Whether any [texts] of a poll holds a private key, telling the person why it was not sent. */
private fun ConversationController.refusesPrivateKeyInPoll(texts: List<String>): Boolean {
    val refused = texts.any { OutgoingSecretDetector.detect(it) != null }
    if (refused) appState.present(R.string.send_private_key_blocked)
    return refused
}

/**
 * Publish a group poll through MDK, as a reply to [reply]'s message when one is selected. A reply to a
 * message that hasn't been sent yet gets the same notice as a text reply; a private key in the question or an
 * option is refused with a notice; native failures are reported, and cancellation must propagate.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun ConversationController.createPoll(
    question: String,
    options: List<String>,
    pollType: PollTypeFfi,
    deadlineDurationSeconds: Long?,
    reply: ReplySnapshot,
): Boolean {
    val account = boundAccountRef ?: return false
    val cleanQuestion = question.trim()
    val cleanOptions = options.map(String::trim)
    val canPublish = canSendWithSeededMembership && !isDirectConversation
    val validDraft =
        cleanQuestion.isNotEmpty() &&
            cleanOptions.size in 2..MAX_POLL_OPTIONS &&
            cleanOptions.none(String::isEmpty) &&
            (deadlineDurationSeconds == null || deadlineDurationSeconds in 1..MAX_POLL_DEADLINE_SECONDS)
    val sendable = canPublish && validDraft && !refusesPrivateKeyInPoll(cleanOptions + cleanQuestion)
    val replyTags = if (sendable) replyTagsForSend(reply).getOrNull() else null
    return if (replyTags == null) {
        false
    } else {
        try {
            appState.withGroupCommitLock(account, group.groupIdHex) {
                check(canSendWithSeededMembership && !isDirectConversation)
                appState.marmotIo {
                    createTaggedPoll(
                        account,
                        group.groupIdHex,
                        cleanQuestion,
                        cleanOptions,
                        pollType,
                        pollDeadlineEpochSeconds(deadlineDurationSeconds, System.currentTimeMillis()),
                        replyTags,
                    )
                }
            }
            clearSentReply(reply)
            true
        } catch (throwable: Throwable) {
            rethrowIfCancellation(throwable)
            appState.presentFailure(R.string.poll_create_failed, "POLL_CREATE", throwable)
            false
        }
    }
}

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
