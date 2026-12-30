package dev.ipf.whitenoise.android.core.agent

import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.retentionDeadlineForSearch
import org.json.JSONObject

private const val CHAT_MESSAGE_KIND = 9uL

private val COMMENTARY_TAG = listOf("phase", "commentary")

/**
 * Reads the agent item MDK projected onto a timeline row.
 *
 * MDK parses kinds 1201 and 1009, keeps the highest version on the item's first-event row and drops
 * answers and controls (kind 1202) from the timeline, so a row needs no folding here. A kind 1201 row
 * without [TimelineMessageRecordFfi.agentItem] is an item MDK could not read, such as the retired
 * shape, and keeps the generic row.
 */
internal object AgentItemReader {
    /** Kind of an agent item's first event. */
    const val ITEM_KIND: ULong = 1201uL

    /** Kind of an answer or a control a person sends to an agent. */
    const val REQUEST_KIND: ULong = 1202uL

    /** True for chat messages tagged as the agent's `phase: commentary`, its narration between tool steps. */
    fun isCommentary(record: AppMessageRecordFfi): Boolean {
        val chatMessage = record.kind == CHAT_MESSAGE_KIND
        return chatMessage && isCommentary(record.tags)
    }

    /** True when [tags] hold exactly `["phase", "commentary"]`, the tag an agent puts on a remark while it works. */
    fun isCommentary(tags: List<MessageTagFfi>): Boolean = tags.any { it.values == COMMENTARY_TAG }

    /** Everything that affects decoding, independent of delivery state, reactions and window position. */
    data class Input(
        val item: AgentItemFfi,
        val rowId: String,
        val sender: String,
        val plaintext: String,
        val tags: List<MessageTagFfi>,
        val firstEventMissing: Boolean,
        val timelineAt: ULong,
        val sourceEpoch: ULong?,
        val fromGroupMessage: Boolean,
        val expiresAt: ULong?,
    )

    /** Captures the fields needed to compare a retained row with a new presentation. */
    fun input(
        record: AppMessageRecordFfi,
        projected: TimelineMessageRecordFfi?,
    ): Input? {
        val item = projected?.agentItem
        if (projected == null || projected.deleted || item == null) return null
        return Input(
            item,
            record.messageIdHex,
            record.sender,
            record.plaintext,
            record.tags,
            projected.agentItemFirstEventMissing,
            projected.timelineAt,
            projected.sourceEpoch,
            fromGroupMessage = projected.sourceMessageIdHex != null,
            expiresAt = retentionDeadlineForSearch(projected),
        )
    }

    /** Captures only decoder fields from a native row, independent of its fresh token and media objects. */
    fun input(row: TimelineMessageRecordFfi): Input? {
        if (row.agentItem == null || row.deleted) return null
        return input(TimelineProjector.toAppMessageRecord(row), row)
    }

    @Volatile
    @VisibleForTesting
    internal var onDecodeForTest: ((String) -> Unit)? = null

    /** Decodes and sanitizes the item body and the row's display fields. */
    fun read(input: Input): AgentItem? {
        onDecodeForTest?.invoke(input.rowId)
        val item = input.item
        val fields = runCatching { JSONObject(item.fieldsJson) }.getOrNull() ?: return null
        return AgentItem(
            rowId = input.rowId,
            agentPubkeyHex = input.sender,
            version = item.version.toLong(),
            state = AgentItemState.of(item.state),
            title = AgentItemSanitizer.singleLine(item.title, MAX_AGENT_LABEL_LENGTH),
            text = AgentItemSanitizer.multiline(input.plaintext, MAX_AGENT_OUTPUT_TEXT_LENGTH),
            itemId = item.itemId,
            session = item.session,
            turn = item.turn,
            body = AgentItemBodyParser.parse(fields, item.harness),
            outputCutLength = input.tags.cutValue("output"),
            // An agent-supplied count can exceed Int; clamp it rather than wrap it for the plural.
            diffsCut =
                input.tags
                    .cutValue("diffs")
                    ?.coerceIn(0L, Int.MAX_VALUE.toLong())
                    ?.toInt() ?: 0,
            cuts = input.tags.otherCuts(),
            startedByMessageId = item.startedByMessageIdHex,
            firstEventMissing = input.firstEventMissing,
            harness = AgentItemSanitizer.singleLine(item.harness, MAX_AGENT_SHORT_TEXT_LENGTH),
            timelineAt = input.timelineAt,
            sourceEpoch = input.sourceEpoch,
            fromGroupMessage = input.fromGroupMessage,
            expiresAt = input.expiresAt,
        )
    }

    /** The item on [projected], or null when the row holds none or its fields cannot be read. */
    fun read(
        record: AppMessageRecordFfi,
        projected: TimelineMessageRecordFfi?,
    ): AgentItem? = input(record, projected)?.let(::read)
}

/** Native placement supplies the thread IDs. The root's kind distinguishes agent threads. */
internal fun TimelineMessageRecordFfi.isAgentThreadRow(): Boolean =
    thread != null && tags.any { it.values == listOf("K", AgentItemReader.ITEM_KIND.toString()) }

/** A person's thread reply still has a normal chat destination for notifications and search. */
internal fun TimelineMessageRecordFfi.isAgentOwnThreadMessage(): Boolean =
    kind == THREAD_MESSAGE_KIND && isAgentThreadRow() && tags.any { it.values == listOf("P", sender) }

/** The number a `cut` tag gives for [name]: how much the agent left out of that field. */
private fun List<MessageTagFfi>.cutValue(name: String): Long? =
    firstOrNull { it.values.getOrNull(0) == "cut" && it.values.getOrNull(1) == name }
        ?.values
        ?.getOrNull(2)
        ?.toLongOrNull()
