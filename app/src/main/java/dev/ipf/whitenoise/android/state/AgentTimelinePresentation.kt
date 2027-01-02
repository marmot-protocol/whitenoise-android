package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSessionReads

/** A bounded view of the current timeline for agent controls. MDK still owns the timeline and agent state. */
internal class AgentTimelinePresentation(
    timeline: () -> List<TimelineMessage>,
    mayContainAgentItems: () -> Boolean,
) {
    /** Defaults to scanning when the caller does not provide an O(1) agent-item guard. */
    constructor(timeline: () -> List<TimelineMessage>) : this(timeline, { true })

    /** The chat's last agent session reads, shared by the reads made while it opens and by its screen. */
    val sessionReads = AgentSessionReads()

    private val source =
        derivedStateOf(structuralEqualityPolicy()) {
            val currentTimeline = timeline()
            if (!mayContainAgentItems()) return@derivedStateOf emptyList()
            currentTimeline.mapNotNull { row ->
                val projected = row.projected ?: return@mapNotNull null
                val item = projected.agentItem ?: return@mapNotNull null
                AgentTimelineSource(
                    id = row.id,
                    messageId = projected.messageIdHex,
                    sender = row.record.sender,
                    item = item,
                    deleted = projected.deleted,
                    invalidated = projected.invalidationStatus != null,
                    input = AgentItemReader.input(row.record, projected),
                    authoritativeOrder = row.authoritativeOrder,
                )
            }
        }

    private val memoLock = Any()
    private var lastSource = emptyList<AgentTimelineSource>()
    private var decoded = Window(emptyList(), emptyMap())
    private val pendingTurns = LinkedHashMap<String, PendingTurn>()

    /** Keeps lazy decodes across updates to unrelated rows and forgets entries that leave the window. */
    val rows: List<AgentTimelineRow> get() = synchronized(memoLock) { window().rows }

    /** Reuses unchanged decoders and removes evicted rows from the lookup. */
    private fun window(): Window {
        val current = source.value
        if (current !== lastSource) {
            val updated =
                current.map { entry ->
                    val retained = decoded.byId[entry.messageId]?.takeIf { it.source.input == entry.input }
                    val item =
                        takePendingTurn(entry) ?: retained?.decoded ?: lazy { entry.input?.let(AgentItemReader::read) }
                    AgentTimelineRow(entry, item)
                }
            decoded = Window(updated, updated.associateBy { it.source.messageId })
            lastSource = current
        }
        return decoded
    }

    /** Uses the displayed row's own plaintext and tags before looking up its item. */
    fun itemFor(row: TimelineMessage): AgentItem? = AgentItemReader.input(row.record, row.projected)?.let(::itemFor)

    /** Reuses a loaded or pending turn decode only when every presentation input matches. */
    fun itemFor(input: AgentItemReader.Input): AgentItem? {
        val cached = synchronized(memoLock) { cachedDecode(input) }
        return if (cached != null) cached.value else AgentItemReader.read(input)
    }

    /** Uses the same inputs for a separately read native row as for an Activity row. */
    fun itemFor(row: TimelineMessageRecordFfi): AgentItem? = AgentItemReader.input(row)?.let(::itemFor)

    /** Keeps one authoritative native turn per sender until the transcript can take the same decode. */
    fun latestTurnItemFor(row: TimelineMessageRecordFfi): AgentItem? =
        AgentItemReader.input(row)?.let { input ->
            synchronized(memoLock) { cachedDecode(input) ?: pendingTurn(input) }.value
        }

    /** A point lookup by input does not subscribe the caller to changes in other rows. */
    private fun cachedDecode(input: AgentItemReader.Input): Lazy<AgentItem?>? {
        val loaded = Snapshot.withoutReadObservation { window().byId[input.rowId] }
        return loaded?.takeIf { it.source.input == input }?.decoded
            ?: pendingTurns[input.sender]?.takeIf { it.input == input }?.decoded
    }

    /** Bounds unconsumed native turns to the size of the transcript window. */
    private fun pendingTurn(input: AgentItemReader.Input): Lazy<AgentItem?> {
        pendingTurns.remove(input.sender)
        val turn = PendingTurn(input, lazy { AgentItemReader.read(input) })
        pendingTurns[input.sender] = turn
        if (pendingTurns.size > LIVE_TIMELINE_WINDOW_CAP) pendingTurns.remove(pendingTurns.keys.first())
        return turn.decoded
    }

    /** Adopts an exact native match once, or drops it if the transcript deleted or invalidated its row. */
    private fun takePendingTurn(entry: AgentTimelineSource): Lazy<AgentItem?>? {
        val turn =
            pendingTurns[entry.sender]
                ?.takeIf { it.input.rowId == entry.messageId && (!entry.usable || it.input == entry.input) }
                ?: return null
        pendingTurns.remove(entry.sender)
        return turn.decoded.takeIf { entry.usable }
    }

    private class PendingTurn(
        val input: AgentItemReader.Input,
        val decoded: Lazy<AgentItem?>,
    )

    private class Window(
        val rows: List<AgentTimelineRow>,
        val byId: Map<String, AgentTimelineRow>,
    )
}

internal data class AgentTimelineSource(
    val id: String,
    val messageId: String,
    val sender: String,
    val item: AgentItemFfi,
    val deleted: Boolean,
    val invalidated: Boolean,
    val input: AgentItemReader.Input?,
    val authoritativeOrder: ULong?,
) {
    val usable: Boolean get() = !deleted && !invalidated

    /** Checks whether this row still supplies controls for [type]. */
    fun isUsableItem(type: String): Boolean = usable && item.itemType == type
}

internal class AgentTimelineRow(
    val source: AgentTimelineSource,
    val decoded: Lazy<AgentItem?>,
) {
    val item: AgentItem? get() = decoded.value
}
