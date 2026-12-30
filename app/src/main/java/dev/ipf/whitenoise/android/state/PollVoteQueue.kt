package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.ui.conversation.PollDraft
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A complete replacement selection, the options it is still changing and the older selections it replaces. */
internal class PollVoteIntent(
    val selection: List<String>,
    val affectedOptions: Set<String>,
    val superseded: Set<Set<String>>,
)

internal enum class PollVoteStatus { IDLE, SUBMITTING, UNCONFIRMED, FAILED }

/** One poll's newest vote. Changed on the main thread, except that an account wipe may clear it from elsewhere. */
internal class PollVoteQueue {
    var intent by mutableStateOf<PollVoteIntent?>(null)
        private set
    var status by mutableStateOf(PollVoteStatus.IDLE)
        private set
    var draining by mutableStateOf(false)
        private set

    /**
     * The selection to preview over [confirmed]. After sending, it bridges the local projection delay only while
     * MDK still reports a selection this vote replaced, so a linked device's newer choice takes over.
     */
    fun shownIntent(confirmed: List<String>): PollVoteIntent? {
        val vote = intent ?: return null
        return vote.takeIf { draining || confirmed.toSet() in vote.superseded }
    }

    /** Captures the newest complete selection. Returns true when the caller must start [drain]. */
    fun offer(
        replacement: List<String>,
        confirmed: List<String>,
    ): Boolean {
        val shown = shownIntent(confirmed)
        val previous = (shown?.selection ?: confirmed).toSet()
        val next = replacement.toSet()
        if (previous == next) return false
        val sending = shown?.affectedOptions?.takeIf { draining }.orEmpty()
        intent =
            PollVoteIntent(
                selection = replacement.toList(),
                affectedOptions = sending + (previous - next) + (next - previous),
                superseded = shown?.superseded.orEmpty() + setOf(confirmed.toSet(), previous) - setOf(next),
            )
        status = PollVoteStatus.SUBMITTING
        if (draining) return false
        draining = true
        return true
    }

    /**
     * Sends one selection at a time until the newest one has an outcome, and returns that outcome's failure.
     * Cancellation drops the choice that was not sent yet.
     */
    suspend fun drain(commit: suspend (List<String>) -> Result<SendAcceptDispositionFfi?>): Throwable? {
        var finished = false
        try {
            return sendPending(commit).also { finished = true }
        } finally {
            if (!finished) clear()
            draining = false
        }
    }

    /** Runs [drain]'s sends. An older vote's failure is dropped because a newer selection already replaced it. */
    private suspend fun sendPending(commit: suspend (List<String>) -> Result<SendAcceptDispositionFfi?>): Throwable? {
        var lastOutcome: Pair<Set<String>, Result<SendAcceptDispositionFfi?>>? = null
        while (true) {
            val sent = intent ?: return null
            val selection = sent.selection.toSet()
            // Toggling back to the last sent selection uses its outcome, so an unknown result is not resent.
            val result = lastOutcome?.takeIf { it.first == selection }?.second ?: commit(sent.selection)
            // A selection replaced before it reached native has no outcome. Keep the last real one.
            if (result.getOrNull() != null || result.isFailure) lastOutcome = selection to result
            val desired = intent ?: return null
            if (selection == desired.selection.toSet()) return settle(result)
        }
    }

    /** Drops a settled preview once MDK reports it or a newer choice, or when voting becomes unavailable. */
    fun reconcile(
        confirmed: List<String>,
        canVote: Boolean,
    ) {
        if (draining) return
        val replaced = intent != null && shownIntent(confirmed) == null
        if (!canVote || replaced) clear()
    }

    /** Returns to MDK's selection and leaves a running [drain] with nothing more to send. */
    fun clear() {
        intent = null
        status = PollVoteStatus.IDLE
    }

    /** A rejected or skipped vote restores MDK's selection; only a rejection shows a notice. */
    private fun settle(result: Result<SendAcceptDispositionFfi?>): Throwable? {
        val disposition = result.getOrNull()
        if (disposition == null) intent = null
        status =
            when (disposition) {
                SendAcceptDispositionFfi.PUBLISHED -> PollVoteStatus.IDLE
                SendAcceptDispositionFfi.ACCEPTED_PENDING -> PollVoteStatus.SUBMITTING
                SendAcceptDispositionFfi.COMPLETION_UNKNOWN -> PollVoteStatus.UNCONFIRMED
                null -> if (result.isFailure) PollVoteStatus.FAILED else PollVoteStatus.IDLE
            }
        return result.exceptionOrNull()
    }
}

/** A poll that certainly was not sent. [token] is its send's, which tells it from another poll that reads the same. */
internal data class UnsentPoll(
    val token: String,
    val draft: PollDraft,
)

/**
 * One conversation's running votes, polls being posted and unsent polls, kept while the row or chat is closed. A
 * settled vote belongs only to the card showing it, so a card that opens later starts from MDK's selection.
 */
internal class ConversationPollVotes {
    private val running = ConcurrentHashMap<String, PollVoteQueue>()

    /** Client tokens of the polls whose submission has not ended yet, so a refused one is still this chat's to keep. */
    private val posting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** This chat's polls that certainly were not sent, oldest first. Create poll opens them again one at a time. */
    val unsentPolls = CopyOnWriteArrayList<UnsentPoll>()

    /** The running vote for this poll, if any. */
    operator fun get(messageId: String): PollVoteQueue? = running[messageId]

    /** Protects this conversation's retained state while a vote runs or the user can reopen an unsent poll. */
    fun mustBeRetained(): Boolean = running.isNotEmpty() || unsentPolls.isNotEmpty()

    /** Registers the poll sent as [token] until [finishPosting]. */
    fun startPosting(token: String) {
        posting += token
    }

    /**
     * Ends the post of [token] and keeps [unsent] for Create poll. Returns whether the post was still this chat's:
     * a sign-out or wipe ends it first, and then nothing is kept.
     */
    fun finishPosting(
        token: String,
        unsent: PollDraft? = null,
    ): Boolean {
        if (unsent != null && token in posting) unsentPolls += UnsentPoll(token, unsent)
        return posting.remove(token)
    }

    /** Keeps [queue] reachable for replacement cards and account wipe until its last selection settles. */
    suspend fun drain(
        messageId: String,
        queue: PollVoteQueue,
        commit: suspend (List<String>) -> Result<SendAcceptDispositionFfi?>,
    ): Throwable? {
        running[messageId] = queue
        try {
            return queue.drain(commit)
        } finally {
            running.remove(messageId, queue)
        }
    }

    /** Drops every follow-up that has not reached native when the account or runtime is wiped. */
    fun clear() {
        running.values.forEach(PollVoteQueue::clear)
        running.clear()
        posting.clear()
        unsentPolls.clear()
    }
}
