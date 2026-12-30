package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentSession
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.lookUpAgent
import dev.ipf.whitenoise.android.state.openSessionName
import dev.ipf.whitenoise.android.state.ownTurn
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.runningTurn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * An agent's latest session and the [turn] to show with it, which can be another session's. [activity] is when the
 * newer of the two landed. [turns] are the last turns of the sessions the read looked at, each running or, for [turn],
 * perhaps ended. [checked] has the other turns known when the read began, by row in the version it knew. The read found
 * none of those running. [serial] orders reads, so a caller can tell whether one began after a change it made. A read
 * that has yet to look for the turn everywhere has none.
 */
internal data class AgentSelectorRead(
    val session: AgentItem?,
    val turn: AgentItem?,
    val activity: ULong,
    /** The session row when it settles requests, so a model confirmation outside the loaded rows still lands. */
    val settlementRow: TimelineMessageRecordFfi? = null,
    val turns: List<AgentItem> = listOfNotNull(turn),
    val checked: Map<String, Long> = emptyMap(),
    val serial: Long = 0L,
) {
    /** The name of the [session] the agent's surfaces show, or null without one. */
    val shownSession: String? get() = session?.session?.takeIf(String::isNotBlank)

    /** Whether this read found [item] not running, in the version it has now or a newer one. */
    fun hasChecked(item: AgentItem): Boolean = checked[item.rowId]?.let { item.version <= it } == true

    /** Whether this read tells anything about [item]. */
    fun knows(item: AgentItem): Boolean = hasChecked(item) || turns.any { it.rowId == item.rowId }

    /**
     * This read with what the agent's turns [seen] elsewhere, oldest first, tell about its own: their newest copies,
     * and the later turns that replaced them in their sessions. Those now [gone] from the chat no longer count.
     */
    fun learning(
        seen: List<AgentItem>,
        gone: Set<String>,
    ): AgentSelectorRead {
        val kept = turns.filterNot { it.rowId in gone }
        val latest = seen.latestTurns(copy(turns = kept)).associateBy { it.namedSession }
        val now = kept.mapNotNull { latest[it.namedSession] }
        val replaced = kept.filter { old -> now.none { it.rowId == old.rowId } }
        val shown = turn?.takeIf { it.rowId !in gone }
        return copy(
            turn = (seen.filter { it.rowId == shown?.rowId } + listOfNotNull(shown)).maxByOrNull { it.version },
            turns = now,
            checked = checked + replaced.associate { it.rowId to it.version },
        )
    }
}

/** The session this turn names, or null. */
internal val AgentItem.namedSession: String? get() = session?.takeIf(String::isNotBlank)

/**
 * The last turn of each session among one agent's turns, oldest first, and those of its latest [read]. In a session the
 * read looked at, that is the read's turn or a later one the read did not know, since older history can load after it.
 * Elsewhere it is the last one known, or none when the read found that one not running. Each session counts on its
 * own, so an ended turn never hides one that another session still works on.
 */
internal fun List<AgentItem>.latestTurns(read: AgentSelectorRead?): List<AgentItem> {
    val found = read?.turns.orEmpty().associateBy { it.namedSession }
    val all = found.values.fold(this) { rows, turn -> rows.withRowsOf(listOf(turn)) }
    val latest =
        all.groupBy { it.namedSession }.mapNotNull { (session, rows) ->
            val turn = found[session]
            if (turn == null) {
                rows.last().takeUnless { read?.hasChecked(it) == true }
            } else {
                val since = rows.dropWhile { it.rowId != turn.rowId }
                since.lastOrNull { it.rowId == turn.rowId || read?.hasChecked(it) != true }
            }
        }
    val ids = latest.mapTo(HashSet()) { it.rowId }
    return all.filter { it.rowId in ids }
}

/**
 * The open chat's last agent reads. They live with the chat's controller, so the reads made before the chat shows are
 * there for its first frame, and a screen rebuilt for the same chat keeps the last good ones until new ones succeed.
 */
@Stable
internal class AgentSessionReads {
    /** Each agent's last successful read, keyed by lowercase key. */
    var latest by mutableStateOf(emptyMap<String, AgentSelectorRead>())
        private set

    /** Agents with at least one finished read, successful or not, keyed by lowercase key. */
    var attempted by mutableStateOf(emptySet<String>())
        private set

    /** The serial the next read will carry. */
    var nextSerial = 1L
        private set

    /** Whether the chat still waits for its first reads, which keeps its composer back. */
    var opening by mutableStateOf(false)
        private set

    /** Lowercase keys of the agents the composer lists before they are read, while the chat opens, else null. */
    private var expected by mutableStateOf<Set<String>?>(null)

    /** Each agent's turns met on the screen, oldest first: the open ones, and those that ended since its last read. */
    private var met = emptyMap<String, List<AgentItem>>()

    /** Turn rows seen to leave the chat, with the [nextSerial] of that moment, until they are met again. */
    private var gone = emptyMap<String, Long>()

    /** The open turns, in the version met, that [learn] has asked a read for. */
    private var asked = emptyMap<String, Long>()

    /**
     * Whether the composer lists [agent]. One that only the chat's first page makes known is not listed until it is
     * read, so that its first entry already has its model.
     */
    fun lists(agent: String): Boolean {
        val key = agent.lowercase()
        return expected?.contains(key) != false || key in attempted
    }

    /** Lists [agents] while the chat opens, because its composer waits for their reads. */
    fun expect(agents: List<String>) {
        expected = expected?.plus(agents.map { it.lowercase() })
    }

    /**
     * Runs the chat's first [read], [opening] until it ends or [budgetMillis] have passed. A longer read goes on and
     * fills the composer in, and one that has nothing to wait for ends before a frame can see it. Until [openPage]
     * ends, the composer lists other agents only once they are read.
     */
    suspend fun open(
        budgetMillis: Long,
        read: suspend () -> Unit,
    ) {
        opening = true
        expected = emptySet()
        runReleasing(budgetMillis, { opening = false }, read)
    }

    /**
     * Waits for [page], which finds the agents that only the chat's first page makes known, then runs [read] on them.
     * They stay out of the composer until it ends or [budgetMillis] have passed.
     */
    suspend fun openPage(
        budgetMillis: Long,
        page: suspend () -> List<String>,
        read: suspend (List<String>) -> Unit,
    ) {
        try {
            val found = page()
            runReleasing(budgetMillis, { expected = null }) { read(found) }
        } finally {
            expected = null
        }
    }

    /**
     * Whether a running session may lie further back than the finished or unnamed [session] item, because no read that
     * looks everywhere has succeeded yet. If one does, the send check refuses New session for that item.
     */
    fun mayHideRunningSession(session: AgentItem): Boolean =
        session.body is AgentItemBody.Session &&
            !session.sessionCanSend &&
            latest[session.agentPubkeyHex.lowercase()]?.serial == 0L

    /** Starts a read, of [agent] when given, and returns its serial. */
    fun begin(agent: String? = null): Long {
        val key = agent?.lowercase()
        if (key != null) met = met + (key to met[key].orEmpty().filter { it.state.isOpen })
        return nextSerial++
    }

    /** The turns of [agent] that a read should tell about: those among [loaded], met elsewhere or in the last read. */
    fun turnsToCheck(
        agent: String,
        loaded: List<AgentItem>,
    ): List<AgentItem> {
        val key = agent.lowercase()
        val own = loaded.filter { it.agentPubkeyHex.lowercase() == key }.withRowsOf(met[key].orEmpty())
        return latest[key]?.turns.orEmpty().fold(own) { rows, turn -> rows.withRowsOf(listOf(turn)) }
    }

    /**
     * Publishes [agent]'s finished [read] on its own, or keeps the last good one when it failed and [read] is null.
     * What was met while it ran still counts. One with the last read's serial found the session but not the turns, so
     * those stay as they are now, not as they were when it began.
     */
    fun finish(
        agent: String,
        read: AgentSelectorRead?,
    ) {
        val key = agent.lowercase()
        if (read != null) {
            val last = latest[key]?.takeIf { it.serial == read.serial }
            val activity = maxOf(read.activity, last?.activity ?: 0uL)
            val left = gone.filterValues { it > read.serial }.keys
            val result =
                last?.copy(session = read.session, activity = activity, settlementRow = read.settlementRow)
                    ?: read.learning(met[key].orEmpty(), left)
            latest = latest + (key to result)
        }
        if (key !in attempted) attempted = attempted + key
    }

    /**
     * Updates the turns of the last reads from [seen], turns met elsewhere, oldest first, and [left], turn rows that
     * have left the chat or no longer count. A turn seen to end stays ended once its row leaves the loaded rows or the
     * page, also while the next read fails. True when a turn seen open is one that no read has told about.
     */
    fun learn(
        seen: List<AgentItem>,
        left: Set<String> = emptySet(),
    ): Boolean {
        val newlyGone = left - gone.keys
        gone = gone - seen.mapTo(HashSet()) { it.rowId } + newlyGone.associateWith { nextSerial }
        val turns = seen.groupBy { it.agentPubkeyHex.lowercase() }
        met =
            (met.keys + turns.keys).associateWith { agent ->
                val all = met[agent].orEmpty().withRowsOf(turns[agent].orEmpty())
                all.filterNot { it.rowId in gone }
            }
        val learned = latest.mapValues { (agent, read) -> read.learning(met[agent].orEmpty(), newlyGone) }
        if (learned != latest) latest = learned
        val unread =
            latest.flatMap { (agent, read) ->
                met[agent].orEmpty().filter { it.state.isOpen && !read.knows(it) && asked[it.rowId] != it.version }
            }
        asked = asked + unread.associate { it.rowId to it.version }
        return unread.isNotEmpty()
    }

    /** Drops the reads of [agents], lowercase keys of agents that left the chat, so a returning one starts afresh. */
    fun forget(agents: Set<String>) {
        met = met - agents
        if (agents.any { it in latest }) latest = latest - agents
    }
}

/** Runs [read] to its end, and [release] once it has ended, was cancelled or has taken [budgetMillis]. */
private suspend fun runReleasing(
    budgetMillis: Long,
    release: () -> Unit,
    read: suspend () -> Unit,
) {
    try {
        coroutineScope {
            val reading = launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { read() } }
            if (reading.isActive) withTimeoutOrNull(budgetMillis) { reading.join() }
            release()
        }
    } finally {
        release()
    }
}

/**
 * Reads [agent]'s current session, with its [shownTurn] among the messages passed on the way to it. A session's own
 * turns are newer than its row, so this is enough to show the agent. Unlike [readAgentSessionAndTurn] it never pages
 * through the rest of the chat for a turn that may not exist, nor far behind a finished session for a running one,
 * since the opening composer waits for it. Null when the read fails.
 */
internal suspend fun ConversationController.readAgentSession(agent: String): AgentSelectorRead? {
    val known = agentTimeline.sessionReads.turnsToCheck(agent, agentTimeline.rows.usableTurns())
    return lookUpAgentRows(agent) {
        resuming {
            val session = currentSession(nearby = true)
            val own = session?.openSessionName?.let { newestSoFar(AGENT_TURN_ITEM, it) }
            val turn = shownTurn(own) { newestSoFar(AGENT_TURN_ITEM) }
            val running =
                known.openSessionsWith(turn).mapNotNull { name ->
                    runningTurn(name) { type, session -> newestSoFar(type, session) }
                }
            selectorRead(session, turn, running, known)
        }
    }
}

/**
 * Reads [agent]'s current session and its [shownTurn], looking through the whole chat when needed, as read [serial].
 * For the session's own turn it looks no further back than the session's row. It also looks up what each session with a
 * turn known to be open works on, since an agent can work in several.
 * Null when the session read fails. When only the turn read fails the result is [previous] with the new session, so
 * callers that wait for this read keep waiting.
 */
internal suspend fun ConversationController.readAgentSessionAndTurn(
    agent: String,
    previous: AgentSelectorRead,
    serial: Long,
): AgentSelectorRead? {
    val known = agentTimeline.sessionReads.turnsToCheck(agent, agentTimeline.rows.usableTurns())
    return lookUpAgentRows(agent) {
        val session = currentSession()
        runCatchingCancellable {
            val turn = shownTurn(session?.let { row -> ownTurn(row) }) { newest(AGENT_TURN_ITEM) }
            val running = known.openSessionsWith(turn).mapNotNull { runningTurn(it) }
            selectorRead(session, turn, running, known).copy(serial = serial)
        }.getOrElse {
            val read = selectorRead(session, turn = null)
            val activity = maxOf(read.activity, previous.activity)
            previous.copy(session = read.session, activity = activity, settlementRow = read.settlementRow)
        }
    }
}

/** The sessions of the open ones among these turns and [turn], each once, with null for turns that name none. */
private fun List<AgentItem>.openSessionsWith(turn: TimelineMessageRecordFfi?): List<String?> {
    val open = filter { it.state.isOpen }.map { it.namedSession }
    val shown = listOfNotNull(turn?.agentItem?.takeIf { it.isOpen }).map { it.session?.takeIf(String::isNotBlank) }
    return (open + shown).distinct()
}

/**
 * The turn to show with an agent's session: the session's [own] newest one while both are open, so that a newer turn of
 * another session does not hide it, else the agent's [newest] turn, which can belong to a session without a row.
 */
private fun shownTurn(
    own: TimelineMessageRecordFfi?,
    newest: () -> TimelineMessageRecordFfi?,
): TimelineMessageRecordFfi? = own?.takeIf { it.agentItem?.isOpen == true } ?: newest()

/** Runs [read] over the chat's history off the main thread; null when it fails or the chat has no account. */
internal suspend fun <T : Any> ConversationController.lookUpAgentRows(
    agent: String,
    read: AgentRowLookup.Look.() -> T,
): T? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable {
        appState.marmotIo { appState.lookUpAgent(this, account, group.groupIdHex, agent, read) }
    }.getOrNull()
}

/** Decodes the rows a look found into the read the agent surfaces show, which settles all [known] turns. */
private fun ConversationController.selectorRead(
    session: TimelineMessageRecordFfi?,
    turn: TimelineMessageRecordFfi?,
    running: List<TimelineMessageRecordFfi> = emptyList(),
    known: List<AgentItem> = emptyList(),
): AgentSelectorRead {
    val shown = turn?.let(agentTimeline::latestTurnItemFor)
    val ended = shown?.takeIf { !it.state.isOpen }
    val turns = running.mapNotNull(agentTimeline::latestTurnItemFor) + listOfNotNull(ended)
    val others = (known + listOfNotNull(shown)).filter { item -> turns.none { it.rowId == item.rowId } }
    return AgentSelectorRead(
        session = session?.let(agentTimeline::itemFor),
        turn = shown,
        activity = maxOf(session?.timelineAt ?: 0u, turn?.timelineAt ?: 0u),
        settlementRow = session?.takeIf { !it.agentItem?.settles.isNullOrEmpty() },
        turns = turns,
        checked = others.groupBy { it.rowId }.mapValues { (_, copies) -> copies.maxOf { it.version } },
    )
}
