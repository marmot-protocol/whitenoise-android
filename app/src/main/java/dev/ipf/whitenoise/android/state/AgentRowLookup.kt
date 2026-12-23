package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The item type of an agent's session row. */
internal const val AGENT_SESSION_ITEM = "session"

/** The item type of an agent's turn row. */
internal const val AGENT_TURN_ITEM = "turn"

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

/** The sessions and turns that rows here belong to, as type and name, but whose own rows are not among [known]. */
private fun List<AgentRowPlace>.workMissingFrom(known: List<AgentRowPlace>): Set<Pair<String, String>> {
    /** The names [name] reads from these rows that no [itemType] row of [known] has. */
    fun missing(
        itemType: String,
        name: (AgentRowPlace) -> String?,
    ): List<Pair<String, String>> {
        val own = known.filter { it.itemType == itemType }.mapTo(HashSet(), name)
        return mapNotNull(name).filter { it.isNotBlank() && it !in own }.map { itemType to it }
    }
    return (missing(AGENT_SESSION_ITEM) { it.session } + missing(AGENT_TURN_ITEM) { it.turn }).toSet()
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

    /** Changed rows a full lookup did not meet where they are, so they are older than [oldest] and not the newest. */
    private val olderRows = HashMap<String, AgentRowPlace>()

    /** Sessions and turns that messages belong to, but whose own rows were looked for once already. */
    private val searchedWork = HashSet<Pair<String, String>>()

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

        /** The newest usable row of [itemType], in [session] when given, or null when the agent has none. */
        fun newest(
            itemType: String,
            session: String? = null,
        ): TimelineMessageRecordFfi? = resuming { search(itemType, session) }

        /**
         * Checks the kept places against MDK, for a caller about to act on the rows this look returns. MDK can hold a
         * session or turn that replaced them before the change stream names it. The look searches from the newest
         * message again when that page holds such a row, or belongs to a session or turn without one, which finds a
         * replacement further back by its own messages.
         */
        fun confirm() =
            resuming {
                if (resumed) {
                    val page = read(query()).messages
                    val missing = page.map { it.place() }.workMissingFrom(places) - searchedWork
                    val placed = page.filter { it.isUsableAgentWork() }.all { it.place() in places }
                    if (missing.isNotEmpty() || !placed) startOver()
                    searchedWork += missing
                }
            }

        /**
         * Runs [block] once the messages after the newest one seen are read. MDK reports a cursor row that has left the
         * history as a plain runtime error, so a look that resumed from kept places then starts over once.
         */
        private fun <T> resuming(block: () -> T): T {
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
         * The newest usable row of [itemType] among the messages read so far, without paging further back. After a
         * session lookup this finds every turn that is newer than the session's row.
         */
        fun newestSoFar(itemType: String): TimelineMessageRecordFfi? = search(itemType, null, pageBack = false)

        /** Returns the newest matching place's current row, reading older pages for it only when [pageBack] is set. */
        private fun search(
            itemType: String,
            session: String?,
            pageBack: Boolean = true,
        ): TimelineMessageRecordFfi? {
            var found: TimelineMessageRecordFfi? = null
            while (found == null) {
                val place =
                    places.lastOrNull { it.itemType == itemType && (session == null || it.session == session) }
                val row = place?.let { rows[it.messageIdHex] ?: readAgain(it) }
                when {
                    place == null -> if (!pageBack || !readOlder()) break
                    row?.isUsableAgentItem(itemType) == false -> places -= place
                    // The row was removed, or MDK moved it, so nothing known about the order holds.
                    row?.place() != place -> startOver()
                    else -> found = row
                }
            }
            return found
        }

        /** Reads the messages after the newest one seen, and starts over for a changed row that is not where it was. */
        private fun catchUp() {
            val named = synchronized(changed) { changed.toMap() }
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

        /** Reads the page before the oldest message seen, or the newest page. False once the start has been read. */
        private fun readOlder(): Boolean {
            if (reachedStart) return false
            // Paging on from a row that has moved since an earlier look would skip the rows it moved over.
            if (!oldestChecked && oldest?.let { readAgain(it)?.place() } != oldest) startOver()
            oldestChecked = true
            val page = read(query(before = oldest))
            places.addAll(0, keep(page))
            val first = page.messages.firstOrNull()?.place()
            if (newest == null) newest = page.messages.lastOrNull()?.place()
            reachedStart = first == null || !page.hasMoreBefore || first.messageIdHex == oldest?.messageIdHex
            oldest = first ?: oldest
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
            return row?.also { rows[place.messageIdHex] = it }
        }

        /** Keeps the page's usable session and turn rows for this look and returns their places. */
        private fun keep(page: TimelinePageFfi): List<AgentRowPlace> {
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
