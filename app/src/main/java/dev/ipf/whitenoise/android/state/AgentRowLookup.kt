package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentTurnPlace
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The item type of an agent's session row. */
internal const val AGENT_SESSION_ITEM = "session"

/** The item type of an agent's turn row. */
internal const val AGENT_TURN_ITEM = "turn"

/**
 * How many pages of an agent's messages a control may read back for a session or turn row that is missing, and the
 * first look of an opening chat for an open session that is older than a finished one.
 */
internal const val AGENT_CHECK_PAGES = 10

/** Why a control is refused when that many pages do not show whether its session or turn was replaced. */
internal const val UNSETTLED_AGENT_WORK = "an agent's newest messages belong to a session or turn without a row nearby"

/**
 * One chat's agent row lookups. A lookup is kept only while a change stream for the chat is open, because a row can
 * land among older messages, where reading newer ones never finds it. Without a stream every lookup starts afresh.
 */
internal class AgentHistory {
    private val lookups = HashMap<String, AgentRowLookup>()
    private var streams = 0

    /** Whether a change stream is open, so lookups are kept. */
    val watched: Boolean @Synchronized get() = streams > 0

    /** Counts a change stream that is now open. Overlapping streams hand the kept lookups over. */
    @Synchronized
    fun streamOpened() {
        streams++
    }

    /** Counts a change stream as closed. The last one takes the lookups with it, since later changes go unseen. */
    @Synchronized
    fun streamClosed() {
        streams--
        if (streams == 0) lookups.clear()
    }

    /** Drops every kept lookup, such as when the account's data is wiped. */
    @Synchronized
    fun clear() = lookups.clear()

    /** The lookup kept for [agent] in [group], or a new one that is forgotten after use while no stream is open. */
    @Synchronized
    fun lookup(
        group: String,
        agent: String,
    ): AgentRowLookup {
        val sender = agent.lowercase()
        return if (streams == 0) {
            AgentRowLookup(group, sender)
        } else {
            lookups.getOrPut(sender) { AgentRowLookup(group, sender) }
        }
    }

    /**
     * Tells the kept lookups which session and turn rows [event] added or changed. A removed row needs no note, since
     * a lookup reads the row it returns from MDK again and starts over when it is gone.
     */
    fun changed(event: MarmotEventFfi) {
        val update = (event as? MarmotEventFfi.ProjectionUpdated)?.update?.update ?: return
        val upserts = update.changes.mapNotNull { (it as? TimelineMessageChangeFfi.Upsert)?.message }
        for (row in update.messages + upserts) {
            if (!row.isUsableAgentWork()) continue
            synchronized(this) { lookups[row.sender.lowercase()] }?.changed(row)
        }
    }
}

/**
 * Where a row sits, with what a search matches it on. MDK orders rows by epoch first, and one built from an edit moves,
 * often within the same second, once the item's first event arrives.
 */
private data class AgentRowPlace(
    val messageIdHex: String,
    val timelineAt: ULong,
    val epoch: ULong?,
    val firstEventMissing: Boolean,
    val itemType: String?,
    val session: String?,
    val turn: String?,
)

/** Where this row sits now. */
private fun TimelineMessageRecordFfi.place(): AgentRowPlace {
    val item = agentItem
    return AgentRowPlace(
        messageIdHex,
        timelineAt,
        sourceEpoch,
        agentItemFirstEventMissing,
        item?.itemType,
        item?.session,
        item?.turn,
    )
}

/** The session and turn this row belongs to, or is the row of, each with its type and name. */
private fun AgentRowPlace.work(): List<Pair<String, String>> =
    listOf(AGENT_SESSION_ITEM to session.orEmpty(), AGENT_TURN_ITEM to turn.orEmpty())
        .filter { (_, name) -> name.isNotBlank() }

/** The sessions and turns that rows here belong to, but whose own rows are not among [known]. */
private fun List<AgentRowPlace>.workMissingFrom(known: List<AgentRowPlace>): Set<Pair<String, String>> {
    val own = known.flatMapTo(HashSet()) { row -> row.work().filter { (type, _) -> type == row.itemType } }
    return flatMap { it.work() }.toSet() - own
}

/**
 * Finds one agent's newest session and turn rows in a chat, in the order MDK stores them. The first lookup pages back
 * from the newest message. Later ones read only messages after the newest one seen, plus the current version of the row
 * they return, and page further back only for a row that no message seen so far holds.
 *
 * Only the rows' places are kept. MDK stays the source of every row's content, state and order.
 */
internal class AgentRowLookup(
    private val group: String,
    private val agent: String,
) {
    /** The usable session and turn rows between [oldest] and [newest], oldest first. */
    private val places = ArrayList<AgentRowPlace>()
    private var newest: AgentRowPlace? = null
    private var oldest: AgentRowPlace? = null
    private var reachedStart = false

    /** Where the change stream last put each row it named since the last lookup. */
    private val changed = HashMap<String, AgentRowPlace>()

    /** Rows a new search did not meet where they are, so they are older than [oldest] and not the newest. */
    private val olderRows = HashMap<String, AgentRowPlace>()

    /** Session and turn rows last read as closed, until the change stream names them. */
    private val closedRows = HashSet<String>()

    /** How many pages were read back by looks for an open session or turn nearby. */
    private var nearbyPages = 0

    /** When the first message known to belong to each session and turn landed, by type and name. */
    private val firstMessages = HashMap<Pair<String, String>, ULong>()

    /** Notes a usable session or turn [row] that was added or changed. */
    fun changed(row: TimelineMessageRecordFfi) {
        synchronized(changed) { changed[row.messageIdHex] = row.place() }
    }

    /** Runs [block] over one consistent look at the history through [read], which blocks on native reads. */
    fun <T> look(
        read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
        block: Look.() -> T,
    ): T = synchronized(this) { Look(read).block() }

    /** Starts the next lookup from the newest message again. */
    private fun forget() {
        places.clear()
        newest = null
        oldest = null
        reachedStart = false
        closedRows.clear()
        nearbyPages = 0
    }

    /** Notes since when [messages] show the agent at work on each session and turn, and which of those are closed. */
    private fun note(messages: List<TimelineMessageRecordFfi>) {
        for (row in messages.filter { it.isUsableAgentWork() }) {
            if (row.isOpenWork()) closedRows -= row.messageIdHex else closedRows += row.messageIdHex
        }
        for (place in messages.map { it.place() }) {
            place.work().forEach { work -> firstMessages.merge(work, place.timelineAt) { a, b -> minOf(a, b) } }
        }
    }

    /**
     * The newest usable row of [itemType] met so far, in [session] when given. [openOnly] passes those read closed, and
     * turns that a later one of their session replaced. The rows of the [passed] sessions do not count.
     */
    private fun kept(
        itemType: String,
        session: String?,
        openOnly: Boolean = false,
        passed: Set<String?> = emptySet(),
    ): AgentRowPlace? {
        val rows = places.asReversed().asSequence().filter { it.itemType == itemType }
        val matching = rows.filter { (session == null || it.session == session) && it.session !in passed }
        if (!openOnly) return matching.firstOrNull()
        val latest = if (itemType == AGENT_TURN_ITEM) matching.distinctBy { it.session } else matching
        return latest.firstOrNull { it.messageIdHex !in closedRows }
    }

    /**
     * The rows that ended each open turn met so far and each of the [known] ones, given by row ID with their session:
     * the later turns of that session, or of any for a turn without one, and the session's newest row when it is
     * closed. A known turn that is not among the rows met is older than all of them. Also gives the IDs of those rows.
     */
    fun endings(known: Map<String, String?>): Pair<Map<String, List<String>>, Set<String>> {
        val turns = places.filter { it.itemType == AGENT_TURN_ITEM }
        val met = turns.filter { it.messageIdHex !in closedRows }
        val open = known + met.associate { it.messageIdHex to it.session?.takeIf(String::isNotBlank) }
        val ends =
            open.mapValues { (turn, session) ->
                val later = turns.drop(turns.indexOfFirst { it.messageIdHex == turn } + 1)
                val closed = session?.let { kept(AGENT_SESSION_ITEM, it) }?.takeIf { it.messageIdHex in closedRows }
                val own = later.filter { session == null || it.session == session }
                (own + listOfNotNull(closed)).map { it.messageIdHex }
            }
        return ends to places.mapTo(HashSet()) { it.messageIdHex }
    }

    /** Where the turn rows met so far sit. */
    val turnPlaces: List<AgentTurnPlace>
        get() =
            places.filter { it.itemType == AGENT_TURN_ITEM }.map {
                AgentTurnPlace(it.messageIdHex, agent, it.session?.takeIf(String::isNotBlank), it.epoch, it.timelineAt)
            }

    /** The usable session and turn rows among [messages] that this lookup has not met, nor knows to be older. */
    private fun unmet(messages: List<TimelineMessageRecordFfi>): List<AgentRowPlace> {
        val stored = messages.filter { it.isUsableAgentWork() }.map { it.place() }
        return stored.filter { it !in places && it != olderRows[it.messageIdHex] }
    }

    /**
     * Session and turn rows that this lookup has not met, from where a row that replaced the newest kept one of
     * [itemTypes], in [session] when given, would be. That is the newest page. When messages there belong to a session
     * or turn without a kept row, it is also from the first of its messages back to the kept row, or one page when
     * there is none, since an agent sends a session's or turn's row before its messages. [keptRow] gives that kept row.
     * Asks [read] every time, however often the row was missing before.
     */
    private fun unmetReplacements(
        itemTypes: List<String>,
        session: String?,
        read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
        keptRow: (itemType: String) -> AgentRowPlace?,
    ): List<AgentRowPlace> {
        val newestPage = read(query()).messages
        note(newestPage)
        val current = newestPage.map { it.place() }.filter { session == null || it.session == session }
        val missing = current.workMissingFrom(places)
        val pages =
            sequence {
                yield(newestPage)
                for (itemType in itemTypes) {
                    val began = missing.filter { it.first == itemType }.mapNotNull { firstMessages[it] }.maxOrNull()
                    if (began == null) continue
                    val replaced = keptRow(itemType)?.timelineAt ?: began
                    // Work that began before the kept row is older than it.
                    if (began >= replaced) yieldAll(pagesBack(began, replaced, read))
                }
            }
        return pages.map(::unmet).firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    /**
     * The agent's messages from second [from] back past second [to], a page at a time through [read]. Fails when
     * [AGENT_CHECK_PAGES] pages do not reach that far.
     */
    private fun pagesBack(
        from: ULong,
        to: ULong,
        read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
    ) = sequence {
        var page = read(query().copy(until = from + 1uL))
        yield(page.messages)
        var pages = 1
        while (page.hasMoreBefore && page.messages.first().timelineAt >= to) {
            check(pages < AGENT_CHECK_PAGES) { UNSETTLED_AGENT_WORK }
            page = read(query(before = page.messages.first().place()))
            yield(page.messages)
            pages++
        }
    }

    /** A page of the agent's messages, next to [before] or [after] when given, else the newest ones. */
    private fun query(
        before: AgentRowPlace? = null,
        after: AgentRowPlace? = null,
    ) = TimelineMessageQueryFfi
        .page(
            group,
            null,
            before?.timelineAt,
            before?.messageIdHex,
            after?.timelineAt,
            after?.messageIdHex,
            CONVERSATION_WINDOW_MAX_ROWS,
        ).copy(sender = agent)

    /** One look at the history. It reads newer messages once, and never reads a row again that it has already read. */
    inner class Look(
        private val read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
    ) {
        private val rows = HashMap<String, TimelineMessageRecordFfi>()
        private var caughtUp = false

        /** Whether this look goes on from kept places, rather than from rows it has read itself. */
        private var resumed = newest != null
        private var oldestChecked = !resumed

        /** The lookup this look is part of, with all the rows met so far. */
        val history: AgentRowLookup get() = this@AgentRowLookup

        /** Whether the agent's messages have been read back to the first one. */
        val complete: Boolean get() = reachedStart

        /**
         * The newest usable row of [itemType], in [session] when given, or null when the agent has none. [openOnly]
         * passes session rows that are closed or name no session, and turns that have ended or were replaced in their
         * session. A search that finds no row reads back to the agent's first message, once for as long as the lookup
         * is kept. With [nearby] it stops after [AGENT_CHECK_PAGES] older pages. The rows of [passed] sessions do not
         * count.
         */
        fun newest(
            itemType: String,
            session: String? = null,
            openOnly: Boolean = false,
            nearby: Boolean = false,
            passed: Set<String?> = emptySet(),
        ): TimelineMessageRecordFfi? =
            resuming {
                search(itemType, session, openOnly = openOnly, nearby = nearby, passed = passed)
            }

        /**
         * Checks that the newest kept rows of [itemTypes], in [session] when given, are still the newest, for a caller
         * about to act on them. MDK can hold a session or turn that replaced them before the change stream names it,
         * and then the look searches from the newest message again. Without a [session], the session row it checks is
         * the [currentSession], and a turn row checked with it is the newest of that session while it is open.
         *
         * When the newest messages belong to work without a kept row, the check reads at most [AGENT_CHECK_PAGES] pages
         * back for each of [itemTypes], and fails when they do not settle it. That refuses the action until the agent's
         * next row or message does. Finding the [currentSession] for it has no such limit. Unless an earlier look found
         * that session, this can read back to the agent's first message.
         *
         * An action can also be refused just once. This happens when only a nearby look came before, the running
         * session's row is further back than that look read, and the newest messages belong to it. The check then finds
         * the row, but only after counting the session as missing, and fails when the row is more than
         * [AGENT_CHECK_PAGES] pages behind the messages read before. The next check knows the row and passes.
         */
        fun confirm(
            vararg itemTypes: String,
            session: String? = null,
        ) = resuming {
            // A look that has started over reads everything down to the rows it returns.
            if (resumed) {
                // Read only when work without a row makes the check compare it with the kept rows.
                val current by lazy(LazyThreadSafetyMode.NONE) {
                    if (session == null && AGENT_SESSION_ITEM in itemTypes) currentSession() else null
                }
                val unmet =
                    unmetReplacements(itemTypes.asList(), session, read) { itemType ->
                        current?.place()?.takeIf { itemType == AGENT_SESSION_ITEM }
                            ?: kept(itemType, session ?: current?.openSessionName)
                    }
                if (unmet.isNotEmpty()) startOver()
                unmet.associateByTo(olderRows) { it.messageIdHex }
            }
        }

        /**
         * Runs [block] once the messages after the newest one seen are read. MDK reports a cursor row that has left the
         * history as a plain runtime error, so a look that resumed from kept places then starts over once. A search in
         * several steps wraps all of them, because a restart also forgets what the earlier steps read.
         */
        fun <T> resuming(block: () -> T): T {
            while (true) {
                try {
                    if (!caughtUp) catchUp()
                    return block()
                } catch (cursorGone: MarmotKitException.Runtime) {
                    if (!resumed) throw cursorGone
                    startOver()
                }
            }
        }

        /**
         * The newest usable row of [itemType], in [session] when given, among the messages read so far, without paging
         * further back. After a session lookup this finds every turn that is newer than the session's row.
         */
        fun newestSoFar(
            itemType: String,
            session: String? = null,
        ): TimelineMessageRecordFfi? = search(itemType, session, pageBack = false)

        /**
         * Returns the newest matching place's current row, reading older pages for it only when [pageBack] is set. With
         * [openOnly] it passes closed rows, which are not read again until the change stream names them. With [nearby]
         * it reads back a bounded number of pages.
         */
        private fun search(
            itemType: String,
            session: String?,
            pageBack: Boolean = true,
            openOnly: Boolean = false,
            nearby: Boolean = false,
            passed: Set<String?> = emptySet(),
        ): TimelineMessageRecordFfi? {
            var found: TimelineMessageRecordFfi? = null
            while (found == null) {
                val place = kept(itemType, session, openOnly, passed)
                val row = place?.let { rows[it.messageIdHex] ?: readAgain(it) }
                when {
                    place == null -> if (!pageBack || !readOlder(nearby)) break
                    row?.isUsableAgentItem(itemType) == false -> places -= place
                    // The row was removed, or MDK moved it, so nothing known about the order holds.
                    row?.place() != place -> startOver()
                    openOnly && !row.isOpenWork() -> closedRows += place.messageIdHex
                    else -> found = row
                }
            }
            return found
        }

        /** Reads the messages after the newest one seen, and starts over for a changed row that is not where it was. */
        private fun catchUp() {
            val named = synchronized(changed) { changed.toMap() }
            closedRows -= named.keys
            if (newest == null) startOver() else readNewer()
            val missed = named.filterValues { it != olderRows[it.messageIdHex] && it !in places }
            if (missed.isNotEmpty()) {
                startOver()
                olderRows += missed
            }
            synchronized(changed) { named.forEach { (id, place) -> changed.remove(id, place) } }
            caughtUp = true
        }

        /** Forgets every place and row, so the search reads from the newest message. */
        private fun startOver() {
            forget()
            rows.clear()
            resumed = false
        }

        /** Reads the messages after the newest one seen. */
        private fun readNewer() {
            var more = true
            while (more) {
                val page = read(query(after = newest))
                places += keep(page)
                page.messages.lastOrNull()?.let { newest = it.place() }
                more = page.hasMoreAfter && page.messages.isNotEmpty()
            }
        }

        /**
         * Reads the page before the oldest message seen, or the newest page. False once the start has been read, or
         * once looks [nearby] have read [AGENT_CHECK_PAGES] pages.
         */
        private fun readOlder(nearby: Boolean): Boolean {
            if (reachedStart || (nearby && nearbyPages >= AGENT_CHECK_PAGES)) return false
            // Paging on from a row that has moved since an earlier look would skip the rows it moved over.
            val check = oldest?.takeUnless { oldestChecked }
            if (check != null && readAgain(check)?.place() != check) startOver()
            oldestChecked = true
            val page = read(query(before = oldest))
            places.addAll(0, keep(page))
            val first = page.messages.firstOrNull()?.place()
            if (newest == null) newest = page.messages.lastOrNull()?.place()
            reachedStart = first == null || !page.hasMoreBefore || first.messageIdHex == oldest?.messageIdHex
            oldest = first ?: oldest
            if (nearby) nearbyPages++
            return true
        }

        /** The current version of the row at [place], or null when its second no longer holds it. */
        private fun readAgain(place: AgentRowPlace): TimelineMessageRecordFfi? {
            var before: AgentRowPlace? = null
            var row: TimelineMessageRecordFfi?
            do {
                val second = query(before).copy(since = place.timelineAt, until = place.timelineAt + 1uL)
                val page = read(second)
                row = page.messages.firstOrNull { it.messageIdHex == place.messageIdHex }
                before = page.messages.firstOrNull()?.place()
            } while (row == null && before != null && page.hasMoreBefore)
            return row?.also {
                note(listOf(it))
                rows[place.messageIdHex] = it
            }
        }

        /** Keeps the page's usable session and turn rows for this look and returns their places. */
        private fun keep(page: TimelinePageFfi): List<AgentRowPlace> {
            note(page.messages)
            val usable = page.messages.filter { it.isUsableAgentWork() }
            val ids = usable.mapTo(HashSet()) { it.messageIdHex }
            usable.associateByTo(rows) { it.messageIdHex }
            olderRows -= ids
            places.removeAll { it.messageIdHex in ids }
            return usable.map { it.place() }
        }
    }
}

/**
 * The session the agent works in: its newest open session row that names a session. A finished row, or the unnamed one
 * an agent sends before any session starts, can be newer. It is returned only when the agent has no open session in the
 * chat (#6056). With [nearby], for a caller that cannot wait for the whole history, only [AGENT_CHECK_PAGES] pages are
 * read back for an open session behind it.
 */
internal fun AgentRowLookup.Look.currentSession(nearby: Boolean = false): TimelineMessageRecordFfi? {
    val newest = newest(AGENT_SESSION_ITEM)
    return newest?.takeIf { it.openSessionName != null }
        ?: newest(AGENT_SESSION_ITEM, openOnly = true, nearby = nearby)
        ?: newest(AGENT_SESSION_ITEM)
}

/**
 * The newest turn of [session], a row this look returned, or null when it is closed or has no turn yet. An agent sends
 * a session's row before its turns, so the search stops at that row and does not read the rest of the history. A
 * session row built from an edit can come after its own turns, so for one of those the search goes on.
 */
internal fun AgentRowLookup.Look.ownTurn(session: TimelineMessageRecordFfi): TimelineMessageRecordFfi? {
    val name = session.openSessionName ?: return null
    if (session.agentItemFirstEventMissing) return newest(AGENT_TURN_ITEM, name)
    // A turn that has moved or a lost cursor makes the look start over, so it reads back to the session's row again.
    return resuming {
        newestSoFar(AGENT_TURN_ITEM, name)
            ?: newest(AGENT_SESSION_ITEM, name)?.let { newestSoFar(AGENT_TURN_ITEM, name) }
    }
}

/**
 * The session this row names while it is open, as an agent requires of a session it takes requests for, or null when it
 * is closed or names none.
 */
internal val TimelineMessageRecordFfi.openSessionName: String?
    get() = agentItem?.takeIf { it.isOpen }?.session?.takeIf(String::isNotBlank)

/** Whether this is the row of a turn that has not ended, or of an open session that it names. */
private fun TimelineMessageRecordFfi.isOpenWork(): Boolean {
    val isTurn = agentItem?.itemType == AGENT_TURN_ITEM
    return if (isTurn) agentItem?.isOpen == true else openSessionName != null
}

/**
 * The newest [runningTurn] of any session, for an agent whose [shown] turn is over while it may still work in another
 * session. An open turn of a closed session is over too, as is one that has [disappeared] while its row is still
 * stored, and one that is [over] by a row that is gone, so the search goes on behind it. Null when [shown] is running
 * or missing, or when the [AGENT_CHECK_PAGES] pages before the messages read so far hold no such turn. Only the row of
 * a found turn's session is looked for further back.
 */
internal fun AgentRowLookup.Look.openTurnBehind(
    shown: TimelineMessageRecordFfi?,
    disappeared: (TimelineMessageRecordFfi) -> Boolean = { false },
    over: (TimelineMessageRecordFfi) -> Boolean = { false },
): TimelineMessageRecordFfi? =
    resuming {
        val works = { turn: TimelineMessageRecordFfi -> !disappeared(turn) && isRunning(turn) && !over(turn) }
        val passed = HashSet<String?>()
        val candidates =
            generateSequence {
                newest(AGENT_TURN_ITEM, openOnly = true, nearby = true, passed = passed)
                    ?.also { passed += it.agentItem?.session }
            }
        if (shown == null || works(shown)) null else candidates.firstOrNull(works)
    }

/** Whether [turn] is the [runningTurn] of its session. */
private fun AgentRowLookup.Look.isRunning(turn: TimelineMessageRecordFfi): Boolean {
    val session = turn.agentItem?.session?.takeIf(String::isNotBlank)
    return runningTurn(session)?.messageIdHex == turn.messageIdHex
}

/**
 * Looks up [agent]'s rows in the open chat's history, on a thread that may block. A cancelled caller stops at the next
 * page instead of finishing a long history.
 */
internal suspend fun <T> WhiteNoiseAppState.lookUpAgent(
    native: MarmotInterface,
    account: String,
    group: String,
    agent: String,
    block: AgentRowLookup.Look.() -> T,
): T {
    val caller = currentCoroutineContext()
    return retainedConversationStates.agentHistory(account, group).lookup(group, agent).look(
        read = { query ->
            caller.ensureActive()
            native.timelineMessages(account, query)
        },
        block = block,
    )
}
