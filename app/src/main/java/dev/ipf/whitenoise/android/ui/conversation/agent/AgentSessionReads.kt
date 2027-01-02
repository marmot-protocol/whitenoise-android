package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.agentTimelineOrder
import dev.ipf.whitenoise.android.core.agent.newestAgentCopy
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.AgentRowPlace
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentSession
import dev.ipf.whitenoise.android.state.hasDisappeared
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.lookUpAgent
import dev.ipf.whitenoise.android.state.newestSoFar
import dev.ipf.whitenoise.android.state.openSessionName
import dev.ipf.whitenoise.android.state.openTurnBehind
import dev.ipf.whitenoise.android.state.ownTurn
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.runningTurn

/**
 * An agent's latest session and the [turn] to show with it, which can be another session's. [activity] is when the
 * newer of the two landed. [turns] are the last turns of the sessions the read looked at, each running or, for [turn],
 * perhaps ended. [checked] has the other turns known when the read began that it looked for, by row in the version it
 * knew. The read found none of those running. [serial] orders reads, so a caller can tell whether one began after a
 * change it made. A read that has yet to look for the turn everywhere has none. The read could not look up the turns
 * of the sessions in [unread], null being the turns that name none. Such a read keeps the last one's [serial], and
 * [began] is always its own. It decided which turns had expired no earlier than at the unix second [since], so one of
 * [turns] can expire before anything waits for its deadline.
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
    val unread: Set<String?> = emptySet(),
    val began: Long = serial,
    val since: ULong = 0uL,
    val returnedWork: List<AgentRowPlace> = emptyList(),
) {
    /** The name of the [session] the agent's surfaces show, or null without one. */
    val shownSession: String? get() = session?.session?.takeIf(String::isNotBlank)

    /** When the [turns] expire, without those this read already took for expired. */
    val deadlines: List<ULong> get() = turns.mapNotNull { it.expiresAt }.filter { it > since }

    /** Whether this read found [item] not running, in the version it has now or a newer one. */
    fun hasChecked(item: AgentItem): Boolean = checked[item.rowId]?.let { item.version <= it } == true

    /** Whether this read tells anything about [item]. */
    fun knows(item: AgentItem): Boolean = hasChecked(item) || turns.any { it.rowId == item.rowId }

    /** A full read can learn that an open turn ended after its search behind that turn already ran. */
    fun endingsLearnedWhileReading(
        left: Set<String>,
        over: AgentOverTurns,
    ): List<AgentItem> {
        if (began <= 0L || serial != began) return emptyList()
        return turns.filter { it.state.isOpen && it in over && it.rowId !in left }
    }

    /**
     * This read with what the agent's turns [seen] elsewhere, oldest first, tell about its own: their newest copies,
     * and the later turns that replaced them in their sessions. Those now [gone] from the chat no longer count.
     */
    fun learning(
        seen: List<AgentItem>,
        gone: Set<String>,
        over: AgentOverTurns,
    ): AgentSelectorRead {
        val kept = turns.filter { it.rowId !in gone && over.accepts(it) }
        val latest = seen.latestTurns(copy(turns = kept), over).associateBy { it.namedSession }
        val now = kept.mapNotNull { latest[it.namedSession] }
        val replaced = kept.filter { old -> now.none { it.rowId == old.rowId } }
        val shown = turn?.takeIf { it.rowId !in gone && over.accepts(it) }
        val copies = seen.filter { it.rowId == shown?.rowId && over.accepts(it) }
        return copy(
            turn = (copies + listOfNotNull(shown)).maxWithOrNull(newestAgentCopy),
            turns = now,
            checked = checked + replaced.associate { it.rowId to it.version },
        )
    }

    /** This read with the [deadlines] an activity page has told for turns it found without one. */
    fun dated(deadlines: Map<String, ULong>): AgentSelectorRead {
        val dated = turns.map { it.dated(deadlines) }
        return copy(turn = turn?.dated(deadlines), turns = dated)
    }

    /** This read with the session that a [newer] one found without finding the turns. */
    fun withSessionOf(newer: AgentSelectorRead): AgentSelectorRead =
        copy(
            session = newer.session,
            activity = maxOf(activity, newer.activity),
            settlementRow = newer.settlementRow,
        )

    /** This read with, for the sessions it left [unread], what the [last] one told about them. */
    fun completedFrom(last: AgentSelectorRead): AgentSelectorRead {
        val found = turns.mapTo(HashSet()) { it.namedSession }
        val kept = last.turns.filter { it.namedSession in unread && it.namedSession !in found }
        val all = (turns + kept).sortedWith(agentTimelineOrder)
        return copy(
            activity = maxOf(activity, last.activity),
            turns = all,
            checked = last.checked - all.mapTo(HashSet()) { it.rowId } + checked,
            unread = emptySet(),
        )
    }
}

/** This read's open turns that have another in their place in [learned], although they are not [gone] from the chat. */
private fun AgentSelectorRead.displacedIn(
    learned: AgentSelectorRead,
    gone: Set<String>,
): List<AgentItem> =
    turns.filter { old ->
        old.state.isOpen && old.rowId !in gone && learned.turns.none { it.rowId == old.rowId }
    }

/** This turn with the deadline that is [expiring] now, or else its own, or else the one among [deadlines]. */
private fun AgentItem.dated(
    deadlines: Map<String, ULong>,
    expiring: Map<String, ULong> = emptyMap(),
): AgentItem {
    val expiry = expiring[rowId] ?: expiresAt ?: deadlines[rowId]
    return if (expiry == expiresAt) this else copy(expiresAt = expiry)
}

/** The session this turn names, or null. */
internal val AgentItem.namedSession: String? get() = session?.takeIf(String::isNotBlank)

/**
 * The last turn of each session among one agent's turns, oldest first, and those of its latest [read]. In a session the
 * read looked at, that is the read's turn or a later one the read did not know, since older history can load after it.
 * Elsewhere it is the last one known, or none when the read found that one not running. Each session counts on its
 * own, so an ended turn never hides one that another session still works on.
 */
internal fun List<AgentItem>.latestTurns(
    read: AgentSelectorRead?,
    over: AgentOverTurns,
): List<AgentItem> {
    val found =
        read
            ?.turns
            .orEmpty()
            .filter(over::accepts)
            .associateBy { it.namedSession }
    val all = found.values.fold(filter(over::accepts)) { rows, turn -> rows.withRowsOf(listOf(turn)) }
    val latest =
        all.groupBy { it.namedSession }.mapNotNull { (session, rows) ->
            val turn = found[session]
            if (turn == null) {
                over.newestAmong(rows)?.takeUnless { read?.hasChecked(it) == true }
            } else {
                over.newestAmong(rows.filter { it.rowId == turn.rowId || read?.hasChecked(it) != true }, since = turn)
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

    /**
     * Each agent's turns met on the screen, oldest first and keyed by lowercase key: the open ones, and the ended ones
     * that no read has told about yet. Every Stop is chosen from these and [latest], wherever the turn was met.
     */
    var met by mutableStateOf(emptyMap<String, List<AgentItem>>())
        private set

    /** The turns that are over although their rows read as open, which stays true once a read finds them the newest. */
    val over = AgentOverTurns()

    /** Turn rows seen to leave the chat, with the [nextSerial] of that moment, until they are met again. */
    @Volatile
    var windowRemovals = emptyMap<String, Long>()
        private set

    val projectionRemovals = AgentProjectionRemovals()

    /** The serial that invalidates a cached negative read for each restored turn. */
    var reopened by mutableStateOf(emptyMap<String, Long>())
        private set

    /** Rows unavailable even if a background sender read still holds an old copy. */
    val absentRows: Set<String> get() = windowRemovals.keys

    /** When each disappearing turn expires, by row ID, as the activity pages have told, wherever it is met itself. */
    @Volatile
    var deadlines = emptyMap<String, ULong>()
        private set

    /**
     * Each agent's open turns that left the chat or had another take their place since its last full read, which tells
     * what became of them. Each row is here once, in its newest version.
     */
    var lost = emptyMap<String, List<AgentItem>>()
        private set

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

    /** Starts a read and returns its serial. */
    fun begin(): Long = nextSerial++

    /**
     * The turns of [agent] that a read should tell about: those among [loaded], met elsewhere, in the last read or
     * seen to leave the chat since.
     */
    fun turnsToCheck(
        agent: String,
        loaded: List<AgentItem>,
    ): List<AgentItem> {
        val key = agent.lowercase()
        val own =
            loaded
                .filter { it.agentPubkeyHex.lowercase() == key && over.accepts(it) }
                .withRowsOf(met[key].orEmpty().filter(over::accepts))
        val read = latest[key]
        val others = read?.turns.orEmpty() + listOfNotNull(read?.turn) + lost[key].orEmpty()
        return others.filter(over::accepts).fold(own) { rows, turn -> rows.withRowsOf(listOf(turn)) }
    }

    /**
     * Publishes [agent]'s finished [read] on its own, or keeps the last good one when it failed and [read] is null.
     * What was met while it ran still counts. One with the last read's serial found the session but not every turn, so
     * those it missed stay as they are now, not as they were when it began. True when a turn met meanwhile hides one
     * the read found running, so that only another read can tell which is the later one. In a session the read could
     * not look into, the retry that follows a failed read does that.
     */
    fun finish(
        agent: String,
        finished: AgentSelectorRead?,
    ): Boolean {
        val key = agent.lowercase()
        var displaced = emptyList<AgentItem>()
        var missedExpiry = false
        if (finished != null) {
            val invalidated = reopened.filterValues { it > finished.began }.keys
            // A read can find a row outside both windows. Keep window-only removals until a window sees the row.
            val restored =
                seenAfterRemoval(finished)
                    .filter { (id, version) -> id in projectionRemovals && over.accepts(id, version) }
                    .keys
            projectionRemovals.restore(restored)
            windowRemovals = windowRemovals - restored
            reopen(restored)
            val read = finished.copy(checked = finished.checked - invalidated)
            val previous = latest[key]
            val last = previous?.takeIf { it.serial == read.serial }
            val left = windowRemovals.filterValues { it > read.began }.keys + projectionRemovals.rows
            val seen = met[key].orEmpty().filter(over::accepts)
            val result =
                when {
                    last == null -> read.learning(seen, left, over)
                    read.unread.isEmpty() && read.began <= last.began -> last.withSessionOf(read)
                    else -> read.completedFrom(last).learning(seen, left, over)
                }
            // Activity can report an already expired turn after this read skipped searching other sessions.
            missedExpiry = result.missedExpiry(deadlines, previous)
            latest = latest + (key to result.dated(deadlines))
            if (last == null) {
                met = met + (key to seen.filter { it.state.isOpen || !result.knows(it) })
                lost = lost + (key to lost[key].orEmpty().filter { it.rowId in left || it in over })
            }
            val newlyEnded = if (last == null) read.endingsLearnedWhileReading(left, over) else emptyList()
            displaced = (read.displacedIn(result, left) + newlyEnded).distinctBy { it.rowId }
            val ended = previous?.displacedIn(result, left).orEmpty().filter { it in over }
            lost = lost.withLostTurns(mapOf(key to displaced + ended))
            displaced = displaced.filterNot { it.namedSession in read.unread }
        }
        if (key !in attempted) attempted = attempted + key
        return displaced.isNotEmpty() || missedExpiry
    }

    /**
     * Updates the turns of the last reads from [seen], turns met elsewhere, oldest first, and [left], turn rows that
     * have left the chat or no longer count. A turn seen to end stays ended once its row leaves the loaded rows or the
     * page, also while the next read fails. True when a turn seen open is one that no read has told about, or when an
     * open one has left or been replaced: a row can also move to where the page does not reach, and only MDK can order
     * turns of one moment, so a read has the last word. Turns that [expiring] names expire at the unix second it gives,
     * which a page can tell without showing the turn. [present] clears removals for rows the projection restored
     * outside the visible windows. [orderedTurns] are from one authoritative window and keep its order.
     * [invalidated] renews a withdrawal even when a page already lost the row and a later read found it again.
     */
    fun learn(
        seen: List<AgentItem>,
        left: Set<String> = emptySet(),
        expiring: Map<String, ULong> = emptyMap(),
        present: Set<String> = emptySet(),
        orderedTurns: List<AgentItem> = emptyList(),
        invalidated: Set<String> = emptySet(),
    ): Boolean {
        val dates = expiring - projectionRemovals.rows
        val missedExpiry = latest.values.any { it.missedExpiry(dates) }
        return learnWindow(
            seen.filter { it.rowId !in projectionRemovals && over.accepts(it) },
            (left - windowRemovals.keys) + invalidated,
            dates,
            present,
            orderedTurns.filter { it.rowId !in projectionRemovals && over.accepts(it) },
        ) ||
            missedExpiry
    }

    private fun learnWindow(
        seen: List<AgentItem>,
        newlyGone: Set<String>,
        expiring: Map<String, ULong>,
        present: Set<String>,
        orderedTurns: List<AgentItem>,
    ): Boolean {
        if (present.isNotEmpty()) {
            windowRemovals = windowRemovals - present
            if (newlyGone.isEmpty() && seen.isEmpty() && expiring.isEmpty()) return false
        }
        deadlines = deadlines + expiring
        windowRemovals = windowRemovals - seen.mapTo(HashSet()) { it.rowId } + newlyGone.associateWith { nextSerial }
        val leaving =
            (met.keys + latest.keys)
                .associateWith { agent ->
                    val turns = met[agent].orEmpty() + latest[agent]?.turns.orEmpty()
                    turns.filter { it.rowId in newlyGone && it.state.isOpen }.distinctBy { it.rowId }
                }.filterValues { it.isNotEmpty() }
        lost = lost.withLostTurns(leaving)
        val turns = seen.groupBy { it.agentPubkeyHex.lowercase() }
        val told =
            latest
                .mapValues { (_, read) -> read.turns.filter { it.expiresAt == null && it.rowId in expiring } }
                .filterValues { it.isNotEmpty() }
        val known =
            (met.keys + turns.keys + told.keys).associateWith { agent ->
                // Of two copies in one version the one seen now counts, since a turn can get its deadline later.
                val remembered = met[agent].orEmpty().filter(over::accepts)
                val dated = told[agent].orEmpty().filter(over::accepts)
                val all = turns[agent].orEmpty().withRowsOf(remembered).withRowsOf(dated)
                all.filterNot { it.rowId in windowRemovals }.map { it.dated(deadlines, expiring) }
            }
        if (known != met) met = known
        reopen(over.observeSessions((seen + orderedTurns).associate { it.rowId to it.sessionTag }))
        reopen(over.drop(newlyGone))
        over.learnWindow(orderedTurns, windowRemovals.keys)
        val learned = latest.mapValues { (agent, read) -> read.learning(met[agent].orEmpty(), newlyGone, over) }
        val displaced = latest.mapValues { (agent, read) -> read.displacedIn(learned.getValue(agent), newlyGone) }
        lost = lost.withLostTurns(displaced)
        if (learned != latest) latest = learned
        met.forEach { (agent, turns) ->
            val candidates = turns.withRowsOf(latest[agent]?.turns.orEmpty()).withRowsOf(lost[agent].orEmpty())
            over.learn(candidates.filterNot { it.rowId in windowRemovals })
        }
        val unread =
            latest.flatMap { (agent, read) ->
                met[agent].orEmpty().filter { it.state.isOpen && !read.knows(it) && asked[it.rowId] != it.version }
            }
        asked = asked + unread.associate { it.rowId to it.version }
        return unread.isNotEmpty() || leaving.isNotEmpty() || displaced.values.any { it.isNotEmpty() }
    }

    /** Restores the known turns and invalidates published and in-flight exclusions. */
    fun reopen(restored: Set<String>) {
        if (restored.isEmpty()) return
        val serial = nextSerial++
        reopened = reopened + restored.associateWith { serial }
        asked = asked - restored
        val returned =
            lost
                .mapValues { (_, rows) -> rows.filter { it.rowId in restored && it.rowId !in windowRemovals } }
                .filterValues { it.isNotEmpty() }
        met = met + returned.mapValues { (agent, rows) -> met[agent].orEmpty().withRowsOf(rows) }
        latest = latest.mapValues { (_, read) -> read.copy(checked = read.checked - restored) }
    }

    /** Drops the reads of [agents], lowercase keys of agents that left the chat, so a returning one starts afresh. */
    fun forget(agents: Set<String>) {
        met = met - agents
        lost = lost - agents
        if (agents.any { it in latest }) latest = latest - agents
    }
}

/** Remembers each agent's lost [turns], retaining the newest copy of a turn lost more than once. */
private fun Map<String, List<AgentItem>>.withLostTurns(turns: Map<String, List<AgentItem>>) =
    this +
        turns.mapValues { (agent, more) ->
            val byRow = (get(agent).orEmpty() + more).groupBy { it.rowId }
            byRow.values.map { copies -> copies.maxWith(newestAgentCopy) }
        }

/**
 * Reads [agent]'s current session, with its [shownTurn] among the messages passed on the way to it. A session's own
 * turns are newer than its row, so this is enough to show the agent. Unlike [readAgentSessionAndTurn] it never pages
 * through the rest of the chat for a turn that may not exist, nor far behind a finished session for a running one,
 * since the opening composer waits for it. Null when the read fails.
 */
internal suspend fun ConversationController.readAgentSession(agent: String): AgentSelectorRead? {
    val known = agentTimeline.sessionReads.turnsToCheck(agent, agentTimeline.rows.usableTurns())
    val since = unixSecondsNow()
    return lookUpAgentRows(agent, known) { native ->
        resuming {
            val session = currentSession(nearby = true)
            val own = session?.openSessionName?.let { newestSoFar(AGENT_TURN_ITEM, it) }
            val turn = shownTurn(own) { newestSoFar(AGENT_TURN_ITEM) }
            val running =
                known.openSessionsWith(turn).mapNotNull { name ->
                    val row = runningTurn(name) { type, session -> newestSoFar(type, session) }
                    row?.takeUnless { isOver(native, it) }
                }
            // It settles only the turns of sessions with a turn among the rows it read; others may lie further back.
            val looked = known.filter { newestSoFar(AGENT_TURN_ITEM, it.namedSession) != null }
            selectorRead(session, turn, running, looked).copy(since = since)
        }
    }
}

/**
 * Reads [agent]'s current session, [shownTurn] and sessions with known open work, paging back when needed.
 * If the shown turn ended or disappeared, checks nearby for open work. A failed session read returns null.
 * A partial turn read bears its own [began][AgentSelectorRead.began] and lists the [unread][AgentSelectorRead.unread]
 * sessions. A failed turn read keeps [previous] with the new session. Both keep the previous serial for a retry.
 */
internal suspend fun ConversationController.readAgentSessionAndTurn(
    agent: String,
    previous: AgentSelectorRead,
    serial: Long,
): AgentSelectorRead? {
    val known = agentTimeline.sessionReads.turnsToCheck(agent, agentTimeline.rows.usableTurns())
    val since = unixSecondsNow()
    return lookUpAgentRows(agent, known, selectorResult = { it.takeIf { it.began == serial } }) { native ->
        val session = currentSession()
        runCatchingCancellable {
            val turn = shownTurn(session?.let { row -> ownTurn(row) }) { newest(AGENT_TURN_ITEM) }
            val behind =
                runCatchingCancellable { openTurnBehind(turn, ::hasDisappeared) { isOver(native, it) } }
            val sessions = known.openSessionsWith(turn, behind.getOrNull())
            val looks =
                sessions.associateWith { name ->
                    runCatchingCancellable { runningTurn(name)?.takeUnless { isOver(native, it) } }
                }
            val unread = looks.filterValues { it.isFailure }.keys
            val running = looks.values.mapNotNull { it.getOrNull() }
            val read = selectorRead(session, turn, running, known, unread)
            val eligible = agentTimeline.sessionReads.awaitingReturn(serial)
            // Publish successful lookups now, and keep the retry scheduled for any incomplete part of the read.
            var completeRead = unread.isEmpty() && behind.isSuccess
            val returned = returnedWork(eligible) { completeRead = false }
            val whole = if (completeRead) serial else previous.serial
            read.copy(serial = whole, began = serial, since = since, returnedWork = returned)
        }.getOrElse {
            previous.withSessionOf(selectorRead(session, turn = null)).copy(returnedWork = emptyList())
        }
    }
}

/** The sessions of the open ones among these turns and the [found] ones, each once, with null for turns without one. */
private fun List<AgentItem>.openSessionsWith(vararg found: TimelineMessageRecordFfi?): List<String?> {
    val open = filter { it.state.isOpen }.map { it.namedSession }
    val others = found.mapNotNull { row -> row?.agentItem?.takeIf { it.isOpen } }
    return (open + others.map { it.session?.takeIf(String::isNotBlank) }).distinct()
}

/**
 * The turn to show with an agent's session: the session's [own] newest one while both are open, so that a newer turn of
 * another session does not hide it, else the agent's [newest] turn, which can belong to a session without a row.
 */
private fun shownTurn(
    own: TimelineMessageRecordFfi?,
    newest: () -> TimelineMessageRecordFfi?,
): TimelineMessageRecordFfi? = own?.takeIf { it.agentItem?.isOpen == true } ?: newest()

/**
 * Runs [read], which gets the runtime too, over the chat's history off the main thread; null when it fails or the chat
 * has no account. Notes which open turns have ended, by the rows it met, of these and those of [known], since what
 * ended one can be gone at the next look.
 */
internal suspend fun <T : Any> ConversationController.lookUpAgentRows(
    agent: String,
    known: List<AgentItem>,
    selectorResult: (T) -> AgentSelectorRead? = { null },
    read: AgentRowLookup.Look.(MarmotInterface) -> T,
): T? {
    val account = conversationAccountRef ?: return null
    return runCatchingCancellable {
        appState.marmotIo {
            val native = this
            appState.lookUpAgent(native, account, group.groupIdHex, agent) {
                noting(this@lookUpAgentRows, native, known, selectorResult) { read(native) }
            }
        }
    }.getOrNull()
}

/**
 * Decodes the rows a look found into the read the agent surfaces show, which settles all [known] turns but those of the
 * [unread] sessions.
 */
private fun ConversationController.selectorRead(
    session: TimelineMessageRecordFfi?,
    turn: TimelineMessageRecordFfi?,
    running: List<TimelineMessageRecordFfi> = emptyList(),
    known: List<AgentItem> = emptyList(),
    unread: Set<String?> = emptySet(),
): AgentSelectorRead {
    val shown = turn?.let(agentTimeline::latestTurnItemFor)
    // An open one that no look confirmed is its session's newest all the same.
    val alone = shown?.takeIf { !it.state.isOpen || it.namedSession in unread }
    val turns = running.mapNotNull(agentTimeline::latestTurnItemFor) + listOfNotNull(alone)
    val told = (known + listOfNotNull(shown)).filter { it.namedSession !in unread }
    val others = told.filter { item -> turns.none { it.rowId == item.rowId } }
    return AgentSelectorRead(
        session = session?.let(agentTimeline::itemFor),
        turn = shown,
        activity = maxOf(session?.timelineAt ?: 0u, turn?.timelineAt ?: 0u),
        settlementRow = session?.takeIf { !it.agentItem?.settles.isNullOrEmpty() },
        turns = turns,
        checked = others.groupBy { it.rowId }.mapValues { (_, copies) -> copies.maxOf { it.version } },
        unread = unread,
    )
}
