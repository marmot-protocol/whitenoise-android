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
            if (!row.isUsableAgentItem(AGENT_SESSION_ITEM) && !row.isUsableAgentItem(AGENT_TURN_ITEM)) continue
            synchronized(this) { lookups[row.sender.lowercase()] }?.changed(row.messageIdHex)
        }
    }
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
    /** Where a row sits, which is all a later read needs to find it again. */
    private data class Place(
        val messageIdHex: String,
        val timelineAt: ULong,
        val itemType: String? = null,
        val session: String? = null,
    )

    /** The usable session and turn rows between [oldest] and [newest], oldest first. */
    private val places = ArrayList<Place>()
    private var newest: Place? = null
    private var oldest: Place? = null
    private var reachedStart = false

    /** Rows the change stream named since the last lookup. */
    private val changed = HashSet<String>()

    /** Changed rows a full lookup did not meet, so they are older than [oldest] and cannot be the newest. */
    private val olderRows = HashSet<String>()

    /** Notes a usable session or turn row that was added or changed. */
    fun changed(messageIdHex: String) {
        synchronized(changed) { changed += messageIdHex }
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

    /** One look at the history. It reads newer messages once, and never reads a row again that it has already read. */
    inner class Look(
        private val read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
    ) {
        private val rows = HashMap<String, TimelineMessageRecordFfi>()
        private var caughtUp = false
        private var resumed = newest != null

        /**
         * The newest usable row of [itemType], in [session] when given, or null when the agent has none. MDK reports a
         * cursor row that has left the history as a plain runtime error, so a look that resumed from kept places then
         * starts over once.
         */
        fun newest(
            itemType: String,
            session: String? = null,
        ): TimelineMessageRecordFfi? {
            while (true) {
                try {
                    if (!caughtUp) catchUp()
                    return search(itemType, session)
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
                    // The row was removed, or MDK moved it, so nothing known about the order holds.
                    row == null -> startOver()
                    row.isUsableAgentItem(itemType) -> found = row
                    else -> places -= place
                }
            }
            return found
        }

        /** Reads the messages after the newest one seen, and starts over for a changed row that is not among them. */
        private fun catchUp() {
            val named = synchronized(changed) { changed.toSet() }
            if (newest == null) startOver() else readNewer()
            val missed = named.filter { id -> id !in olderRows && places.none { it.messageIdHex == id } }
            if (missed.isNotEmpty()) {
                startOver()
                olderRows += missed
            }
            synchronized(changed) { changed -= named }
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
            val page = read(query(before = oldest))
            places.addAll(0, keep(page))
            val first = page.messages.firstOrNull()?.place()
            if (newest == null) newest = page.messages.lastOrNull()?.place()
            reachedStart = first == null || !page.hasMoreBefore || first.messageIdHex == oldest?.messageIdHex
            oldest = first ?: oldest
            return true
        }

        /** The current version of the row at [place], or null when it is no longer there. */
        private fun readAgain(place: Place): TimelineMessageRecordFfi? =
            read(query().copy(since = place.timelineAt, until = place.timelineAt + 1uL))
                .messages
                .firstOrNull { it.messageIdHex == place.messageIdHex }
                ?.also { rows[place.messageIdHex] = it }

        /** Keeps the page's usable session and turn rows for this look and returns their places. */
        private fun keep(page: TimelinePageFfi): List<Place> {
            val usable =
                page.messages.filter {
                    it.isUsableAgentItem(AGENT_SESSION_ITEM) || it.isUsableAgentItem(AGENT_TURN_ITEM)
                }
            val ids = usable.mapTo(HashSet()) { it.messageIdHex }
            usable.associateByTo(rows) { it.messageIdHex }
            olderRows -= ids
            places.removeAll { it.messageIdHex in ids }
            return usable.map { it.place() }
        }

        /** A page of the agent's messages, next to [before] or [after] when given, else the newest ones. */
        private fun query(
            before: Place? = null,
            after: Place? = null,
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

        /** Where this row sits, with what a search matches it on. */
        private fun TimelineMessageRecordFfi.place(): Place {
            val item = agentItem
            return Place(messageIdHex, timelineAt, item?.itemType, item?.session)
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
