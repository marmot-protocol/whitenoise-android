package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.state.AgentLiveness
import dev.ipf.whitenoise.android.state.RuntimeEventStream
import dev.ipf.whitenoise.android.state.TimelineMessage
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A native timeline holding [rows] in canonical order, oldest first, answering reads by sender, time and cursor in
 * pages as MDK does, and keeping every query it answers. While [failing], every read throws as a native failure would.
 * Any other native call is refused.
 */
internal class FakeAgentTimeline(
    rows: List<TimelineMessage> = emptyList(),
) {
    @Volatile
    var records: List<TimelineMessageRecordFfi> = rows.mapNotNull { it.projected }

    @Volatile
    var failing = false

    /** Whether reads that page back from an earlier message fail, as when only a long search breaks. */
    @Volatile
    var failingOlderPages = false

    /** Whether a read only answers with rows of the asked chat; otherwise all rows are in every chat. */
    @Volatile
    var separateChats = false

    /** Rows that newer messages have pushed off the activity page. */
    @Volatile
    var offPage = emptySet<String>()

    /** Agents whose every read fails. */
    val failingSenders: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether a read fails for a reason of the test's own, asked at each read with its query. */
    @Volatile
    var failingWhen: (TimelineMessageQueryFfi) -> Boolean = { false }

    /** Agents whose reads wait for their latch. */
    val heldSenders = ConcurrentHashMap<String, CountDownLatch>()

    /** Encodes an account id as its public key; until it is set that fails. */
    @Volatile
    var publicKeyOf: ((String) -> String)? = null

    /** Reads refused by any of the failures above. */
    @Volatile
    var failures = 0
        private set

    /** Runs after each answered read, before its caller goes on. */
    @Volatile
    var afterRead: () -> Unit = {}

    /** Every query, in the order they arrived. */
    val queries = CopyOnWriteArrayList<TimelineMessageQueryFfi>()

    /**
     * How many reads paged back through the history from an earlier message, for [sender] alone when given. A read
     * bounded to a time range does not count.
     */
    fun olderPages(sender: String? = null): Int {
        val older = queries.filter { it.beforeMessageId != null && it.since == null }
        return older.count { sender == null || it.sender == sender }
    }

    private val streams = CopyOnWriteArrayList<EventStream>()

    /** How many streams of changes are open. */
    val openStreams: Int get() = streams.size

    /** Ends every open stream, as when the connection to the events breaks. */
    fun endStreams() = streams.forEach { it.destroy() }

    /** Opens a stream of the changes made with [put] and [remove]. */
    fun openEvents(): RuntimeEventStream = EventStream().also { streams += it }

    /** Replaces [row]'s earlier version and moves it to [index], as when an item's first event follows an edit. */
    fun move(
        row: TimelineMessageRecordFfi,
        index: Int,
    ) {
        records = records.filterNot { it.messageIdHex == row.messageIdHex }
        put(row, index)
    }

    /** Adds [row] at [index], the newest place by default, or replaces its earlier version where it is. */
    fun put(
        row: TimelineMessageRecordFfi,
        index: Int = records.size,
    ) {
        val existing = records.indexOfFirst { it.messageIdHex == row.messageIdHex }
        records =
            records.toMutableList().apply { if (existing >= 0) set(existing, row) else add(index, row) }
        report(row, TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.AGENT_ITEM, row))
    }

    /** Takes [row] out of history and reports why it left. */
    fun remove(
        row: TimelineMessageRecordFfi,
        reason: TimelineRemoveReasonFfi = TimelineRemoveReasonFfi.PRUNED,
    ) {
        records = records.filterNot { it.messageIdHex == row.messageIdHex }
        report(row, TimelineMessageChangeFfi.Remove(row.messageIdHex, reason))
    }

    /** Sends one change to [row]'s chat to every open stream. */
    private fun report(
        row: TimelineMessageRecordFfi,
        change: TimelineMessageChangeFfi,
    ) {
        val event = agentProjectionEvent(row.groupIdHex, change)
        streams.forEach { it.events.trySend(event) }
    }

    /** A native interface backed by this timeline. */
    fun marmot(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "agent-timeline-fixture"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "timelineMessages" -> read(args!![1] as TimelineMessageQueryFfi)
                "npub" -> checkNotNull(publicKeyOf) { "no public keys" }(args!![0] as String)
                else -> throw UnsupportedOperationException(name)
            }
        } as MarmotInterface

    /** A native interface that only reports this timeline's changes. */
    fun eventRuntime(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { _, method, _ ->
            check(method.name.substringBefore('-') == "subscribeEvents") { method.name }
            NativeEvents.create(openEvents())
        } as MarmotInterface

    /** Answers [query] with the rows on one side of its cursor, nearest the cursor first and never over its limit. */
    fun read(query: TimelineMessageQueryFfi): TimelinePageFfi {
        queries += query
        query.sender?.let(heldSenders::get)?.await(HOLD_SECONDS, TimeUnit.SECONDS)
        if (fails(query)) {
            failures++
            error("native read failed")
        }
        val rows = records.filter { query.covers(it) }
        val end = query.beforeMessageId?.let { rows.cursor(it) } ?: rows.size
        val start = query.afterMessageId?.let { rows.cursor(it) + 1 } ?: 0
        val side = rows.subList(start, end)
        val limit = query.limit?.toInt() ?: side.size
        val page = if (query.afterMessageId != null) side.take(limit) else side.takeLast(limit)
        val first = page.firstOrNull()?.let(rows::indexOf) ?: start
        return TimelinePageFfi(
            page,
            hasMoreBefore = first > 0,
            hasMoreAfter = first + page.size < rows.size,
        ).also { afterRead() }
    }

    /** Whether one of the failures above refuses [query]. */
    private fun fails(query: TimelineMessageQueryFfi): Boolean {
        val olderPageFails = failingOlderPages && query.beforeMessageId != null
        val senderFails = query.sender?.let(failingSenders::contains) == true
        return failing || failingWhen(query) || olderPageFails || senderFails
    }

    /** Whether [row] is from the asked sender, holds the searched text and lands inside the asked time range. */
    private fun TimelineMessageQueryFfi.covers(row: TimelineMessageRecordFfi): Boolean {
        if (separateChats && row.groupIdHex != groupIdHex) return false
        val from = since ?: ULong.MIN_VALUE
        val senderMatches = sender == null || row.sender.equals(sender, ignoreCase = true)
        val textMatches = search?.let { row.plaintext.contains(it, ignoreCase = true) } ?: true
        return senderMatches && textMatches && row.timelineAt >= from && (until?.let { row.timelineAt < it } ?: true)
    }

    /** The place of a cursor row, or the plain runtime error MDK gives for one that has left the history. */
    private fun List<TimelineMessageRecordFfi>.cursor(messageIdHex: String): Int =
        indexOfFirst { it.messageIdHex == messageIdHex }
            .takeIf { it >= 0 } ?: throw MarmotKitException.Runtime("timeline cursor not found")

    /** [stream] as the native runtime hands it out. */
    private class NativeEvents private constructor() : EventsSubscription(NoPointer) {
        private lateinit var stream: RuntimeEventStream

        /** Waits for the next change. */
        override suspend fun next(): MarmotEventFfi? = stream.next()

        /** Stops hearing of changes. */
        override fun destroy() = stream.destroy()

        companion object {
            /** Skips the native handle's cleaner, which Robolectric's module boundary blocks. */
            fun create(stream: RuntimeEventStream): NativeEvents {
                val type = Class.forName("sun.misc.Unsafe")
                val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                val allocate = type.getMethod("allocateInstance", Class::class.java)
                return (allocate.invoke(unsafe, NativeEvents::class.java) as NativeEvents).also { it.stream = stream }
            }
        }
    }

    /** One open stream of this timeline's changes. */
    private inner class EventStream : RuntimeEventStream {
        val events = Channel<MarmotEventFfi>(Channel.UNLIMITED)

        /** Waits for the next change. */
        override suspend fun next(): MarmotEventFfi? = events.receiveCatching().getOrNull()

        /** Stops hearing of changes. */
        override fun destroy() {
            streams -= this
            events.close()
        }
    }

    private companion object {
        const val HOLD_SECONDS = 20L
    }
}

/** The runtime event for one [change] to [group]'s timeline, in the transcript harness's account. */
internal fun agentProjectionEvent(
    group: String,
    change: TimelineMessageChangeFfi,
) = MarmotEventFfi.ProjectionUpdated(
    RuntimeProjectionUpdateFfi(
        AgentRecordingFixtures.VIEWER_ID,
        "alice",
        TimelineProjectionUpdateFfi(
            group,
            emptyList(),
            listOf(change),
            null,
            ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
        ),
    ),
)

/** This agent row once its session or turn has finished. */
internal fun TimelineMessageRecordFfi.finished() = copy(agentItem = agentItem?.copy(state = AgentItemStateFfi.DONE))

/** Session, turn and message rows of one agent, for histories longer than a recording. */
internal class AgentHistoryRows(
    val sender: String = AgentRecordingFixtures.AGENT_ID,
) {
    private val recorded =
        AgentRecordingFixtures.load("codex_approval_allowed", events = 3).mapNotNull { it.projected }
    private val session = recorded.first { it.agentItem?.itemType == "session" }.copy(sender = sender)
    private val turn = recorded.first { it.agentItem?.itemType == "turn" }.copy(sender = sender)

    /**
     * Makes ids of this sender's rows that no other sender's share, in MDK's form however long [name] and the sender
     * are, and sorted by the start of [name].
     */
    private fun id(name: Any): String {
        val start = "$name-${sender.take(8)}".encodeToByteArray()
        val whole = MessageDigest.getInstance("SHA-256").digest("$name-$sender".encodeToByteArray())
        val (sorting, unique) = listOf(start, whole).map { bytes -> bytes.joinToString("") { "%02x".format(it) } }
        return sorting.take(48).padEnd(48, '0') + unique.take(16)
    }

    /**
     * The usable row of session [name], which landed at [at], reporting [model] when given. Each of [choices] is a
     * setting's id with the values it offers, the first of them current. Only [prompters] may prompt the agent, when
     * given.
     */
    fun session(
        name: String,
        at: Int,
        model: String? = null,
        version: Int = 1,
        choices: Map<String, List<String>> = emptyMap(),
        prompters: List<String>? = null,
    ): TimelineMessageRecordFfi {
        val item = checkNotNull(session.agentItem)
        val fields = JSONObject(item.fieldsJson)
        val settings = JSONArray()
        model?.let { settings.put(JSONObject().put("id", AGENT_MODEL_SETTING_ID).put("value", it)) }
        choices.forEach { (id, values) ->
            val setting = JSONObject().put("id", id).put("label", id).put("value", values.first())
            settings.put(setting.put("options", JSONArray(values)))
        }
        val body = fields.getJSONObject("body").put("settings", settings)
        prompters?.let {
            body.put("rights", JSONObject().put("prompt", JSONArray(it)).put("approve", "everyone"))
        }
        return session.copy(
            messageIdHex = id(name),
            timelineAt = at.toULong(),
            agentItem = item.copy(session = name, fieldsJson = fields.toString(), version = version.toULong()),
        )
    }

    /** The finished row, naming no session, that an agent sends at [at] to a chat it has no session in yet. */
    fun placeholder(at: Int): TimelineMessageRecordFfi {
        val row = session("placeholder", at).finished()
        return row.copy(agentItem = row.agentItem?.copy(session = null))
    }

    /** The notice by which the agent says at [at] that its connector is [status]. */
    fun notice(
        status: String,
        at: Int,
    ): TimelineMessageRecordFfi {
        val row = placeholder(at)
        val report = JSONObject().put("status", status).put("updated_at", at).put("heartbeat_secs", 900)
        val body = JSONObject().put("kind", "status").put("liveness", report)
        val fields = JSONObject().put("body", body).toString()
        val item = row.agentItem?.copy(itemType = AgentLiveness.NOTICE_ITEM, fieldsJson = fields)
        val text = status.replaceFirstChar(Char::uppercase)
        return row.copy(messageIdHex = id("notice-$at"), plaintext = text, agentItem = item)
    }

    /** The usable row of turn [name] in session [session], which landed at [at]. */
    fun turn(
        name: String,
        session: String?,
        at: Int,
        version: Int = 1,
    ): TimelineMessageRecordFfi =
        turn.copy(
            messageIdHex = id(name),
            timelineAt = at.toULong(),
            agentItem = turn.agentItem?.copy(session = session, turn = name, version = version.toULong()),
        )

    /** [count] ordinary messages of the agent, the first at [from]. */
    fun messages(
        count: Int,
        from: Int,
    ): List<TimelineMessageRecordFfi> =
        List(count) { index ->
            val at = from + index
            turn.copy(messageIdHex = id(at), timelineAt = at.toULong(), agentItem = null)
        }

    /** One message item the agent wrote at [at], working in turn [name] of [session]. */
    fun output(
        name: String,
        session: String,
        at: Int,
    ): TimelineMessageRecordFfi =
        turn.copy(
            messageIdHex = id(at),
            timelineAt = at.toULong(),
            agentItem = turn.agentItem?.copy(itemType = "message", session = session, turn = name),
        )
}
