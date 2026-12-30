package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi

/**
 * An open screen's look through what people already sent, for the agents this device does not know yet. Notifications
 * settle for a sender's newest messages; this one goes back until the first item an agent sent or the start of the
 * chat, because an agent can have written many ordinary messages since.
 *
 * It remembers for as long as the screen lasts how far it got with everyone, so [look] may be cancelled and called
 * again with a new list at any time and goes on where it was, however many people there are. After that a changed chat
 * costs a look at its new messages, not at everyone in it. The notification routing is not told who is no agent: the
 * next message can come from one who has become an agent. [read] answers off the main thread.
 */
internal class AgentHistoryScan(
    private val read: suspend (TimelineMessageQueryFfi) -> TimelinePageFfi,
    private val onAgent: (AgentCandidate) -> Unit,
) {
    /** The time and ID of the oldest message read of each person whose history goes on. */
    private val reached = HashMap<AgentCandidate, Pair<ULong, String>>()

    /** Those whose whole history was read, or who turned out to be an agent. */
    private val settled = HashSet<AgentCandidate>()

    /** Each chat as it was when the look at its people began, or when its new messages were last read. */
    private val seen = HashMap<String, ChatListItem>()

    /**
     * Looks at [candidates] from [chats], one page at a time. Everyone's newest messages come first and then everyone's
     * next ones, so a person with a long history does not hold up an agent further down the list. A failed read ends
     * the look at that person or chat until the next call.
     */
    suspend fun look(
        chats: List<ChatListItem>,
        candidates: List<AgentCandidate>,
    ) {
        val current = chats.associateBy { it.group.groupIdHex }
        for ((group, people) in candidates.groupBy({ it.groupIdHex }, { it.accountIdHex })) {
            val chat = current[group] ?: continue
            val before = seen[group]
            val changed = before != null && before.projection != chat.projection
            if (before == null || changed && readNews(group, before.latestAt, people)) seen[group] = chat
        }
        val found = HashSet<String>()
        var open = candidates.filterNot { it in settled }
        while (open.isNotEmpty()) {
            open = open.filter { it.accountIdHex !in found && readNext(it, found) }
        }
    }

    /** Finds agents among [people] in what [group] received after [since], and returns whether all of it was read. */
    private suspend fun readNews(
        group: String,
        since: ULong?,
        people: List<String>,
    ): Boolean {
        var page = page(group, sender = null, before = null)
        while (page != null) {
            page.messages
                .filter { it.provesAgent }
                .mapTo(HashSet()) { it.sender.lowercase() }
                .filter { it in people }
                .forEach { settle(AgentCandidate(it, group), agent = true) }
            val oldest = page.messages.firstOrNull()
            if (oldest == null || !page.hasMoreBefore || oldest.timelineAt < (since ?: 0uL)) return true
            page = page(group, sender = null, before = oldest.timelineAt to oldest.messageIdHex)
        }
        return false
    }

    /** Reads the next page of [candidate]'s messages and returns whether there are more to read. */
    private suspend fun readNext(
        candidate: AgentCandidate,
        found: MutableSet<String>,
    ): Boolean {
        val page = page(candidate.groupIdHex, candidate.accountIdHex, reached[candidate]) ?: return false
        val oldest = page.messages.firstOrNull()?.takeIf { page.hasMoreBefore }
        val agent = page.messages.any { it.provesAgent }
        if (agent) found += candidate.accountIdHex
        if (agent || oldest == null) {
            settle(candidate, agent)
        } else {
            reached[candidate] = oldest.timelineAt to oldest.messageIdHex
        }
        return candidate !in settled
    }

    /** Ends the look at [candidate], who is an [agent] or whose whole history shows none. */
    private fun settle(
        candidate: AgentCandidate,
        agent: Boolean,
    ) {
        settled += candidate
        reached -= candidate
        if (agent) onAgent(candidate)
    }

    /** The messages in [group] before the message [before], or its newest ones; null when they could not be read. */
    private suspend fun page(
        group: String,
        sender: String?,
        before: Pair<ULong, String>?,
    ): TimelinePageFfi? {
        val rows = if (before == null) AGENT_PROBE_ROWS else CONVERSATION_WINDOW_MAX_ROWS
        val query = TimelineMessageQueryFfi.page(group, null, before?.first, before?.second, null, null, rows)
        return runCatchingCancellable { read(query.copy(sender = sender)) }.getOrNull()
    }
}

/**
 * The look through the stored messages of [accountRef]. Each page waits its turn behind searches and an opening
 * conversation, and leaves them the database in between.
 */
internal fun WhiteNoiseAppState.agentHistoryScan(accountRef: String) =
    AgentHistoryScan(
        read = { query -> marmotIo { messageSearchNativeGate.read { timelineMessages(accountRef, query) } } },
        onAgent = { rememberFoundAgent(accountRef, it) },
    )
