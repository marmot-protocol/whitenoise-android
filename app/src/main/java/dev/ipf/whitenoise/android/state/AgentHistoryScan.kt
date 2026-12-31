package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi

/**
 * The look through what people already sent, for the agents this device does not know yet. Notifications
 * settle for a sender's newest messages; this one goes back until the first item an agent sent or the start of the
 * chat, because an agent can have written many ordinary messages since.
 *
 * It remembers how far it got with everyone, so [look] may be cancelled and called again with a new list at any time
 * and goes on where it was, however many people there are. [AgentHistoryScans] keeps it while the list is closed. After
 * that a changed chat costs a look at its new messages, not at everyone in it. The notification routing is not told who
 * is no agent: the next message can come from one who has become an agent. An item that arrives late, behind messages
 * that were read already, is not looked for but [reported][noticed]. [read] answers off the main thread.
 */
internal class AgentHistoryScan(
    private val read: suspend (TimelineMessageQueryFfi) -> TimelinePageFfi,
    private val onAgent: (AgentCandidate) -> Unit,
) {
    /** The time and ID of the oldest message read of each person whose history goes on. */
    private val reached = HashMap<AgentCandidate, Pair<ULong, String>>()

    /** Those the current look read again from their newest message, because the place it had [reached] was gone. */
    private val restarted = HashSet<AgentCandidate>()

    /** Those whose whole history was read, or who turned out to be an agent. */
    private val settled = HashSet<AgentCandidate>()

    /** What a chat's row said, and its latest time, when the look at its people began or its news were last read. */
    private val seen = HashMap<String, Pair<ChatListRowFfi?, ULong?>>()

    /** Everyone found so far. The badges remember only a limited number of agents, and nobody here is dropped. */
    var agents by mutableStateOf(emptySet<String>())
        private set

    /** How often events were missed. The next [look] after that reads everyone again. */
    var gaps by mutableIntStateOf(0)
        private set

    /** The [gaps] that the look has made up for. */
    private var coveredGaps = 0

    /** How many reads of the current look failed. */
    private var failures = 0

    /** Whether an agent can be missing because a read failed. The next [look] that reads everything clears it. */
    var failed by mutableStateOf(false)
        private set

    /**
     * Looks at [candidates] from [chats], one page at a time. Everyone's newest messages come first and then everyone's
     * next ones, so a person with a long history does not hold up an agent further down the list. A failed read ends
     * the look at that person or chat until the next call.
     */
    suspend fun look(
        chats: List<ChatListItem>,
        candidates: List<AgentCandidate>,
    ) {
        failures = 0
        restarted.clear()
        startOverAfterGap()
        val current = chats.associateBy { it.group.groupIdHex }
        for ((group, people) in candidates.groupBy({ it.groupIdHex }, { it.accountIdHex })) {
            val chat = current[group] ?: continue
            val before = seen[group]
            val changed = before != null && before.first != chat.projection
            if (before == null || changed && readNews(group, before.second, people)) {
                seen[group] = chat.projection to chat.latestAt
            }
        }
        val found = HashSet<String>()
        var open = candidates.filterNot { it in settled }
        while (open.isNotEmpty()) {
            open = open.filter { it.accountIdHex !in found && readNext(it, found) }
        }
        failed = failures > 0
    }

    /** Says that items may have come in without being [noticed], also behind what was read. May run on any thread. */
    @Synchronized
    fun missedEvents() {
        gaps++
    }

    /** Lists [agent], who sent an item, wherever that item sits in the history. May run on any thread. */
    @Synchronized
    fun noticed(agent: AgentCandidate) {
        agents += agent.accountIdHex
        onAgent(agent)
    }

    /** Forgets how far everyone was read when events were missed since. Whoever was found stays. */
    private fun startOverAfterGap() {
        val missed = gaps
        if (missed == coveredGaps) return
        coveredGaps = missed
        reached.clear()
        settled.clear()
        seen.clear()
    }

    /**
     * Finds agents among [people] in what [group] received after [since], and returns whether all of it was read. An
     * agent that has left again is looked at anew should it come back.
     */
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
                .map { AgentCandidate(it, group) }
                .forEach { if (it.accountIdHex in people) settle(it, agent = true) else settled -= it }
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
        if (agent) noticed(candidate)
    }

    /** The messages in [group] before the message [before], or its newest ones; null when they could not be read. */
    private suspend fun page(
        group: String,
        sender: String?,
        before: Pair<ULong, String>?,
    ): TimelinePageFfi? {
        val rows = if (before == null) AGENT_PROBE_ROWS else CONVERSATION_WINDOW_MAX_ROWS
        val query = TimelineMessageQueryFfi.page(group, null, before?.first, before?.second, null, null, rows)
        return runCatchingCancellable { read(query.copy(sender = sender)) }
            .getOrElse {
                // MDK reports a cursor message that has left the history as a plain runtime error, so the look at this
                // person starts over once.
                val lost = before != null && sender != null && it is MarmotKitException.Runtime
                if (lost && restarted.add(AgentCandidate(sender, group))) return page(group, sender, before = null)
                failures++
                failed = true
                null
            }
    }
}

/** Keeps the look of the last used account and runtime, so opening the list again does not read everything again. */
internal class AgentHistoryScans {
    private var owner: Pair<String, Int>? = null
    private var scan: AgentHistoryScan? = null

    /** The look of [accountRef] in this [runtime], which [create] starts when another one was kept. */
    @Synchronized
    fun of(
        accountRef: String,
        runtime: Int,
        create: () -> AgentHistoryScan,
    ): AgentHistoryScan =
        scan?.takeIf { owner == accountRef to runtime } ?: create().also {
            owner = accountRef to runtime
            scan = it
        }

    /** Lists [agent] in the look of [accountRef] if that is the one kept; a later look reads the item itself. */
    @Synchronized
    fun noticed(
        accountRef: String,
        agent: AgentCandidate,
    ) {
        if (owner?.first == accountRef) scan?.noticed(agent)
    }

    /** Has the kept look read everyone again, because events were missed. */
    @Synchronized
    fun missedEvents() {
        scan?.missedEvents()
    }

    /** Forgets the look of an account that [remove] accepts. */
    @Synchronized
    fun removeAccounts(remove: (String) -> Boolean) {
        if (owner?.first?.let(remove) != true) return
        owner = null
        scan = null
    }
}

/** Tells the kept look about everyone whose agent items [event] adds, also behind messages it has already read. */
internal fun WhiteNoiseAppState.noteAgentItems(event: MarmotEventFfi) {
    val projection = (event as? MarmotEventFfi.ProjectionUpdated)?.update ?: return
    val upserts = projection.update.changes.mapNotNull { (it as? TimelineMessageChangeFfi.Upsert)?.message }
    (projection.update.messages + upserts)
        .filter { it.provesAgent }
        .mapTo(HashSet()) { AgentCandidate(it.sender.lowercase(), projection.update.groupIdHex) }
        .forEach { runtimeMirrors.agentHistoryScans.noticed(projection.accountLabel, it) }
}

/**
 * The look through the stored messages of [accountRef]. Each page waits its turn behind searches and an opening
 * conversation, and leaves them the database in between.
 */
internal fun WhiteNoiseAppState.agentHistoryScan(accountRef: String): AgentHistoryScan =
    runtimeMirrors.agentHistoryScans.of(accountRef, runtimeGeneration) {
        AgentHistoryScan(
            read = { query -> marmotIo { messageSearchNativeGate.read { timelineMessages(accountRef, query) } } },
            onAgent = { rememberFoundAgent(accountRef, it) },
        )
    }
