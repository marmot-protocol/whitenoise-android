package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader

/** A bounded view of the current timeline for agent controls. MDK still owns the timeline and agent state. */
internal class AgentTimelinePresentation(
    timeline: () -> List<TimelineMessage>,
) {
    private val source =
        derivedStateOf(structuralEqualityPolicy()) {
            timeline().mapNotNull { row ->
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
                )
            }
        }

    private val memoLock = Any()
    private var lastSource = emptyList<AgentTimelineSource>()
    private var decoded = Window(emptyList(), emptyMap())

    /** Keeps lazy decodes across updates to unrelated rows and forgets entries that leave the window. */
    val rows: List<AgentTimelineRow> get() = window().rows

    /** Reuses unchanged decoders and removes evicted rows from the lookup. */
    private fun window(): Window =
        synchronized(memoLock) {
            val current = source.value
            if (current !== lastSource) {
                val updated =
                    current.map { entry ->
                        val retained = decoded.byId[entry.messageId]?.takeIf { it.source.input == entry.input }
                        val item = retained?.decoded ?: lazy { entry.input?.let(AgentItemReader::read) }
                        AgentTimelineRow(entry, item)
                    }
                decoded = Window(updated, updated.associateBy { it.source.messageId })
                lastSource = current
            }
            decoded
        }

    /** Uses the displayed row's own plaintext and tags before looking up its item. */
    fun itemFor(row: TimelineMessage): AgentItem? = AgentItemReader.input(row.record, row.projected)?.let(::itemFor)

    /** Reuses the decoded item only when every presentation input matches the loaded row. */
    fun itemFor(input: AgentItemReader.Input): AgentItem? {
        val cached = window().byId[input.rowId]?.takeIf { it.source.input == input }
        return if (cached != null) cached.item else AgentItemReader.read(input)
    }

    /** Uses the same inputs for a separately read native row as for an Activity row. */
    fun itemFor(row: TimelineMessageRecordFfi): AgentItem? = AgentItemReader.input(row)?.let(::itemFor)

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
