package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentRowMoment
import dev.ipf.whitenoise.android.state.AGENT_SESSION_ITEM
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.AgentRowPlace
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.hasTimelineRow
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * The turns of a chat that are over although their own rows still read as open, each with the rows that ended it: the
 * later turns of its session (any session for an untagged turn) and the closed session. The status, details and Stop
 * use this evidence after a row that ended the turn is pruned. Model prompts use the turn reported by MDK.
 *
 * A sender-history read or an ordered window supplies MDK's order, including across epochs and chat upgrades.
 * Across separate reads, [AgentRowMoment] uses timestamps within one epoch. Matching epoch numbers after a chat
 * upgrade can still leave the order ambiguous.
 */
@Stable
internal class AgentOverTurns {
    /** The rows that ended each turn, and the second each of them landed. */
    private val enders = mutableStateMapOf<String, TurnEndings>()

    /** Newer projection copies can arrive while a history read is still processing older rows. */
    private val observed = mutableStateMapOf<String, AgentSessionTag>()

    /** A rebuilt history can correct a withdrawn retag when nothing changed while it read. */
    @Volatile
    var sessionObservation = 0L
        private set

    /** Versions once observed but missing from a complete, rebuilt sender history. */
    private var withdrawnVersions by mutableStateOf(emptyMap<String, LongRange>())

    /** Whether the latest native history correction still admits this row's version. */
    fun accepts(
        rowId: String,
        version: Long,
    ): Boolean = !withdrawnVersions.containsVersion(rowId, version)

    /** Order from adjacent stable rows in the native windows. */
    private var order by mutableStateOf(AgentTurnOrder(emptyMap()))

    /** Whether there is evidence that [turn] is over in its currently named session. */
    operator fun contains(turn: AgentItem): Boolean {
        val endings = enders[turn.rowId] ?: return false
        return endings.session == turn.namedSession
    }

    /** Takes what one agent's turns prove by their moments or by their order within one authoritative window. */
    @Synchronized
    fun learn(
        turns: List<AgentItem>,
        inProjectionOrder: Boolean = false,
    ) {
        val current = turns.filterNot { it.firstEventMissing || retagged(it.rowId, it.sessionTag) }
        if (inProjectionOrder) {
            order = order.withWindow(current.filter { it.sourceEpoch != null }.map { it.rowId })
        }
        for ((index, turn) in current.withIndex()) {
            if (!turn.state.isOpen) continue
            val knownEarlier = order.earlier.reachableFrom(listOf(turn.rowId))
            val following =
                if (inProjectionOrder) {
                    current.drop(index + 1).filter { it.sourceEpoch != null }
                } else {
                    val successors = order.successorsOf(turn.rowId)
                    current.filter { it.rowId in successors || it.moment.isAfter(turn.moment) }
                }
            val later =
                following.filter {
                    turn.namedSession.includesTurnIn(it.namedSession) && it.rowId !in knownEarlier
                }
            val ends =
                (endingRows(turn.rowId, turn.namedSession) - knownEarlier) +
                    later.associate { it.rowId to EndingRow(it.moment, it.sessionTag) }
            keep(turn.rowId, TurnEndings(turn.namedSession, ends))
        }
    }

    /**
     * Takes what a look at an agent's [history] tells about the open turns it met and the [known] ones. Rows it did not
     * meet keep what they told, since MDK can have pruned them. False when a newer observation superseded this read.
     */
    fun learn(
        history: AgentRowLookup,
        known: List<AgentItem>,
        isPruned: (AgentItem) -> Boolean,
        rebuiltAt: Long?,
        gone: () -> Set<String>,
    ): Boolean {
        val excluded = gone()
        val rows = history.met.filterNot { it.messageIdHex in excluded }
        val met = rows.associateBy { it.messageIdHex }
        val (usable, earlier) =
            synchronized(this) {
                known.filterNot { it.rowId in excluded || it.firstEventMissing || retagged(it.rowId, it.sessionTag) } to
                    order.earlier
            }
        val learned = history.endings(rows, usable, earlier, isPruned)
        return synchronized(this) {
            if (usable.any { retagged(it.rowId, it.sessionTag) }) return@synchronized false
            val restored = rows.filter { retagged(it.messageIdHex, it.sessionTag) }
            if (restored.isNotEmpty()) {
                if (rebuiltAt != sessionObservation) return@synchronized false
                for (row in restored) {
                    val id = row.messageIdHex
                    val prior = observed.getValue(id)
                    val through = maxOf(prior.version, withdrawnVersions[id]?.last ?: prior.version)
                    withdrawnVersions =
                        if (row.sessionTag.version < through) {
                            withdrawnVersions + (id to (row.sessionTag.version + 1..through))
                        } else {
                            withdrawnVersions - id
                        }
                    observed[id] = row.sessionTag
                }
                sessionObservation++
            }
            val unavailable = gone()
            val observedNow = met - unavailable
            val currentTurns =
                rows.filter {
                    it.itemType == AGENT_TURN_ITEM && !it.firstEventMissing && it.messageIdHex !in unavailable
                }
            order = order.withWindow(currentTurns.filter { it.epoch != null }.map { it.messageIdHex })
            for ((turn, endings) in learned) {
                // A lookup can still exclude a restored row until the selector publishes it. A fresh removal drops
                // its ending explicitly; a lookup that did not see the row can only leave that evidence as it was.
                val previous = endingRows(turn, endings.session).stillPossible(observedNow, turn, endings.session)
                val earlierRows = order.earlier.reachableFrom(listOf(turn))
                val ends = previous + (endings.rows - unavailable) - earlierRows
                keep(turn, endings.copy(rows = ends))
            }
            true
        }
    }

    /** Uses a shared native observation to rule out timestamp-based replacements among the available candidates. */
    fun newestAmong(
        turns: List<AgentItem>,
        since: AgentItem? = null,
    ): AgentItem? = order.newest(turns, since)

    /** A move to another session can undo an ending. Returns turns that lost their last ending. */
    @Synchronized
    fun observeSessions(
        sessions: Map<String, AgentSessionTag>,
        fromProjection: Boolean = false,
    ): Set<String> {
        val updated =
            sessions.filter { (id, tag) ->
                val newer = tag.version > (observed[id]?.version ?: Long.MIN_VALUE)
                newer && (fromProjection || !withdrawnVersions.containsVersion(id, tag.version))
            }
        if (updated.isEmpty()) return emptySet()
        if (fromProjection) withdrawnVersions = withdrawnVersions - updated.keys
        observed.putAll(updated)
        sessionObservation++
        val reopened = HashSet<String>()
        for ((turn, endings) in enders.toMap()) {
            if (endings.session == null) continue
            val rows = endings.rows.filterNot { (id, row) -> id in updated && retagged(id, row.tag) }
            keep(turn, endings.copy(rows = rows))
            if (rows.isEmpty()) reopened += turn
        }
        return reopened
    }

    /** A later session tag supersedes a delayed copy even when that copy is the first decoded one. */
    fun retagged(
        rowId: String,
        tag: AgentSessionTag,
    ): Boolean =
        withdrawnVersions.containsVersion(rowId, tag.version) ||
            observed[rowId]?.let { it.version > tag.version && it.name != tag.name } == true

    /** Removes [gone] as ending evidence and returns turns that lost their last ending. */
    @Synchronized
    fun drop(gone: Set<String>): Set<String> =
        buildSet {
            if (gone.isEmpty()) return@buildSet
            for ((turn, endings) in enders.toMap()) {
                val rows = endings.rows - gone
                keep(turn, endings.copy(rows = rows))
                if (rows.isEmpty()) add(turn)
            }
        }

    /**
     * Whether the turn [rowId], which MDK takes for running, is over all the same. A row that ended it and that MDK
     * still has, by [isStored], no longer does: it was deleted, it moved to before this turn, or the session is open
     * again. One that MDK no longer has ended it for good. Nothing changes when [isStored] fails.
     */
    fun isOver(
        rowId: String,
        session: String?,
        isStored: (rowId: String, at: ULong) -> Boolean,
    ): Boolean {
        val endings = enders[rowId]?.takeIf { it.session == session } ?: return false
        val over = endings.rows.any { (end, row) -> !isStored(end, row.moment.at) }
        if (!over) synchronized(this) { if (enders[rowId] == endings) enders.remove(rowId) }
        return over
    }

    private fun endingRows(
        rowId: String,
        session: String?,
    ): Map<String, EndingRow> = enders[rowId]?.takeIf { it.session == session }?.rows.orEmpty()

    private fun keep(
        turn: String,
        endings: TurnEndings,
    ) {
        if (endings.rows.isEmpty()) {
            enders -= turn
        } else if (enders[turn] != endings) {
            enders[turn] = endings
        }
    }
}

/** Screen copies must match both projection retags and rebuilt history corrections. */
internal fun AgentOverTurns.accepts(item: AgentItem): Boolean = !retagged(item.rowId, item.sessionTag)

/** Keeps one window's order within each sender after dropping rows already known to be gone. */
internal fun AgentOverTurns.learnWindow(
    orderedTurns: List<AgentItem>,
    gone: Set<String>,
) {
    val turnsByAgent = orderedTurns.filterNot { it.rowId in gone }.groupBy { it.agentPubkeyHex.lowercase() }
    for (turns in turnsByAgent.values) learn(turns, inProjectionOrder = true)
}

/** Checks whether [version] is among the versions withdrawn for [rowId]. */
private fun Map<String, LongRange>.containsVersion(
    rowId: String,
    version: Long,
): Boolean = this[rowId]?.contains(version) == true

/** The rows that ended a turn in its [session], and the second each of them landed. */
private data class TurnEndings(
    val session: String?,
    val rows: Map<String, EndingRow>,
)

/** Native predecessors with a successor index shared by all session selections until the order changes. */
internal data class AgentTurnOrder(
    val earlier: Map<String, Set<String>>,
) {
    private val later by lazy {
        val following = HashMap<String, MutableList<String>>()
        for ((later, predecessors) in earlier) {
            for (row in predecessors) following.getOrPut(row, ::ArrayList).add(later)
        }
        following
    }

    /** Records adjacent rows because overlapping native windows connect the rest of their order. */
    fun withWindow(ordered: List<String>): AgentTurnOrder {
        val edges =
            buildMap {
                putAll(earlier)
                for ((before, after) in ordered.zipWithNext()) {
                    put(after, get(after).orEmpty() + before)
                }
            }
        return AgentTurnOrder(edges)
    }

    /** A shared row connects native windows even when it belongs to a different session. */
    fun successorsOf(rowId: String): Set<String> = later.reachableFrom(listOf(rowId))

    /** Chooses the newest turn if the native order contradicts the order of the candidate list. */
    fun newest(
        turns: List<AgentItem>,
        since: AgentItem?,
    ): AgentItem? {
        val start = turns.indexOfFirst { it.rowId == since?.rowId }
        val successors = since?.takeIf { start > 0 }?.let { successorsOf(it.rowId) }.orEmpty()
        val candidates = turns.filterIndexed { index, turn -> index >= start || turn.rowId in successors }
        val superseded = earlier.reachableFrom(candidates.map { it.rowId })
        return candidates.lastOrNull { it.rowId !in superseded }
    }
}

/** Follows links between rows even when the intermediate rows no longer occur in the displayed window. */
private fun Map<String, Collection<String>>.reachableFrom(rows: List<String>): Set<String> =
    buildSet {
        val pending = ArrayDeque(rows)
        while (pending.isNotEmpty()) {
            for (earlier in this@reachableFrom[pending.removeFirst()].orEmpty()) {
                if (add(earlier)) pending.addLast(earlier)
            }
        }
    }

private data class EndingRow(
    val moment: AgentRowMoment,
    val tag: AgentSessionTag,
)

internal data class AgentSessionTag(
    val name: String?,
    val version: Long,
)

internal val AgentItem.sessionTag: AgentSessionTag get() = AgentSessionTag(namedSession, version)

private val AgentRowPlace.sessionTag: AgentSessionTag get() = AgentSessionTag(namedSession, version)

private val AgentItem.moment: AgentRowMoment get() = AgentRowMoment(sourceEpoch, timelineAt)

private val AgentRowPlace.moment: AgentRowMoment get() = AgentRowMoment(epoch, timelineAt)

private val AgentRowPlace.namedSession: String? get() = session?.takeIf(String::isNotBlank)

/** A turn with no session tag yields to any later turn from its sender. */
private fun String?.includesTurnIn(session: String?): Boolean = this == null || this == session

/** A partial read cannot disprove a turn ending when it only sees the successor at the same place. */
private fun Map<String, EndingRow>.stillPossible(
    met: Map<String, AgentRowPlace>,
    turn: String,
    session: String?,
): Map<String, EndingRow> =
    filter { (id, ending) ->
        val row = met[id] ?: return@filter true
        turn !in met &&
            row.itemType == AGENT_TURN_ITEM &&
            !row.firstEventMissing &&
            session.includesTurnIn(row.namedSession) &&
            row.moment == ending.moment
    }

/**
 * The rows that ended each open turn met so far and each of the [known] ones, with the second each landed: the later
 * turns of its session, or of any for a turn without one, and the session's newest row when it is closed. MDK's order
 * tells which turns are later. For a known turn that was not met, only the moments can: it may be older than the rows
 * met or have landed among them since.
 */
private fun AgentRowLookup.endings(
    rows: List<AgentRowPlace>,
    known: List<AgentItem>,
    earlierByOrder: Map<String, Set<String>>,
    isPruned: (AgentItem) -> Boolean,
): Map<String, TurnEndings> {
    val turns = rows.filter { it.itemType == AGENT_TURN_ITEM }
    val turnIds = turns.mapTo(HashSet()) { it.messageIdHex }
    val absent = known.filterNot { it.rowId in turnIds }
    val pruned = HashMap<String, Boolean>()

    /** A row without its first event moves once that arrives, so it is no proof. */
    fun List<AgentRowPlace>.ending(session: String?): Map<String, EndingRow> {
        val last = rows.lastOrNull { it.itemType == AGENT_SESSION_ITEM && it.namedSession == session }
        val closed = last?.takeIf { session != null && isClosed(it) }
        val ends = filter { session.includesTurnIn(it.namedSession) } + listOfNotNull(closed)
        return ends
            .filterNot { it.firstEventMissing }
            .associate { it.messageIdHex to EndingRow(it.moment, it.sessionTag) }
    }
    val unmet =
        absent.filter { it.state.isOpen }.associate { item ->
            val earlier = earlierByOrder.reachableFrom(listOf(item.rowId))
            val later =
                turns.filter {
                    it.messageIdHex !in earlier && it.moment.isAfter(item.moment)
                }
            item.rowId to TurnEndings(item.namedSession, later.ending(item.namedSession))
        }
    val open =
        turns.withIndex().filterNot { (_, turn) -> isClosed(turn) }.associate { (place, turn) ->
            val earlier = earlierByOrder.reachableFrom(listOf(turn.messageIdHex))
            val remembered =
                absent.filter {
                    !turn.firstEventMissing &&
                        turn.namedSession.includesTurnIn(it.namedSession) &&
                        it.rowId !in earlier &&
                        it.moment.isAfter(turn.moment) &&
                        pruned.getOrPut(it.rowId) { isPruned(it) }
                }
            val ends =
                turns.drop(place + 1).ending(turn.namedSession) +
                    remembered.associate { it.rowId to EndingRow(it.moment, it.sessionTag) }
            turn.messageIdHex to TurnEndings(turn.namedSession, ends)
        }
    return unmet + open
}

/**
 * Runs [read] and then notes which open turns have ended, by the rows the look met: these and the [known] ones. It does
 * so for a read that fails too, since a row that it did meet can be gone at the next look.
 * Only [selectorResult] can supply freshly selected turns that were read after their removal.
 */
internal fun <T> AgentRowLookup.Look.noting(
    controller: ConversationController,
    native: MarmotInterface,
    known: List<AgentItem>,
    selectorResult: (T) -> AgentSelectorRead? = { null },
    read: AgentRowLookup.Look.() -> T,
): T {
    val account = controller.conversationAccountRef ?: return read()
    val groupId = controller.group.groupIdHex
    val reads = controller.agentTimeline.sessionReads
    val observation = reads.over.sessionObservation
    var presenceFailure: Throwable? = null
    var current = true
    var selected: AgentSelectorRead? = null
    val result =
        try {
            read().also { selected = selectorResult(it) }
        } finally {
            // Before catching up, a row that has moved can still be kept where it was.
            if (caughtUp) {
                val isPruned: (AgentItem) -> Boolean = { turn ->
                    runCatchingCancellable {
                        !native.hasTimelineRow(account, groupId, turn.rowId, turn.timelineAt)
                    }.getOrElse { failure ->
                        presenceFailure = failure
                        false
                    }
                }
                val rebuiltAt = observation.takeUnless { resumed }
                current =
                    reads.over.learn(history, known, isPruned, rebuiltAt) {
                        val restored = selected?.let(reads::seenAfterRemoval).orEmpty()
                        (reads.absentRows + reads.projectionRemovals.rows) - restored.keys
                    }
                if (!current) startOver()
            }
        }
    presenceFailure?.let { throw it }
    check(current) { "An agent row changed session during the lookup" }
    return result
}

/**
 * Whether the turn of [row] has a remembered ending in its current session. Asks [native] which ending rows
 * it still has. A failed presence check fails the Stop request.
 */
internal fun ConversationController.isOver(
    native: MarmotInterface,
    row: TimelineMessageRecordFfi,
): Boolean {
    val account = checkNotNull(conversationAccountRef)
    val session = row.agentItem?.session?.takeIf(String::isNotBlank)
    return agentTimeline.sessionReads.over.isOver(row.messageIdHex, session) { end, at ->
        native.hasTimelineRow(account, group.groupIdHex, end, at)
    }
}
