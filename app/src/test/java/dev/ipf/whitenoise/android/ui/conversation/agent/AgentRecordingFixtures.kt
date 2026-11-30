package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import org.json.JSONObject

/**
 * Real marmot-agents sessions as the timeline rows MDK hands an app.
 *
 * Each recording line is one agent event. A `message` becomes the agent's kind 9 chat message with
 * its turn tag. Every other type becomes a kind 1201 row at the item's first event, and each later
 * version replaces that row's projected [AgentItemFfi] and plain text, as MDK's projection does.
 */
internal object AgentRecordingFixtures {
    val VIEWER_ID = "11".repeat(32)
    val AGENT_ID = "22".repeat(32)
    val GROUP_ID = "44".repeat(32)

    /** Returns the rows the activity sheet lists for [rows], minus [deletedIds]. */
    fun activityRows(
        rows: List<TimelineMessage>,
        deletedIds: Set<String> = emptySet(),
    ): List<TimelineMessage> {
        val page = TimelinePageFfi(rows.mapNotNull { it.projected }, false, false)
        return activityHistoryRows(page, deletedIds)
    }

    /**
     * Loads [name] from `src/test/resources/agent-recordings`. [events] keeps only the first events,
     * to show a turn mid-way; [prompt] adds the viewer's message that started the turn.
     */
    fun load(
        name: String,
        events: Int = Int.MAX_VALUE,
        prompt: String? = null,
        firstId: Int = 1,
    ): List<TimelineMessage> {
        val lines =
            checkNotNull(javaClass.classLoader?.getResourceAsStream("agent-recordings/$name.jsonl")) { name }
                .bufferedReader()
                .readLines()
                .filter(String::isNotBlank)
                .take(events)
        val builder = Builder(firstId)
        prompt?.let { builder.chat(VIEWER_ID, it, turn = null) }
        lines.forEach { builder.event(JSONObject(it)) }
        return builder.rows
    }

    private class Builder(
        private var next: Int,
    ) {
        val rows = mutableListOf<TimelineMessage>()
        private val rowOfItem = HashMap<String, Int>()
        private val versions = HashMap<String, Long>()

        /** Applies one recorded event, adding a chat message or creating or revising its item row. */
        fun event(event: JSONObject) {
            val type = event.getString("type")
            val itemId = event.getString("item")
            val turn = event.optString("turn").takeIf(String::isNotEmpty)
            if (type == "message") {
                if (itemId !in rowOfItem) rowOfItem[itemId] = chat(AGENT_ID, event.getString("text"), turn)
                return
            }
            val version = (versions[itemId] ?: 0L) + 1L
            versions[itemId] = version
            val fields = JSONObject().put("type", type).put("body", event.optJSONObject("body") ?: JSONObject())
            val item =
                AgentItemFfi(
                    version = version.toULong(),
                    state = AgentItemStateFfi.valueOf(event.getString("state").uppercase()),
                    title = event.getString("title"),
                    harness = event.getString("harness"),
                    itemId = itemId,
                    seq = event.getLong("seq").toULong(),
                    itemType = type,
                    fieldsJson = fields.toString(),
                    session = event.optString("session").takeIf(String::isNotEmpty),
                    turn = turn,
                    startedByMessageIdHex = null,
                    settles = emptyList(),
                    alerts = false,
                )
            val text = event.getString("text")
            val index = rowOfItem[itemId]
            if (index == null) {
                rowOfItem[itemId] = add(AGENT_ID, AgentItemReader.ITEM_KIND, text, emptyList(), plainDocument(""), item)
            } else {
                val row = rows[index]
                rows[index] =
                    row.copy(
                        record = row.record.copy(plaintext = text),
                        projected = row.projected?.copy(plaintext = text, agentItem = item),
                    )
            }
        }

        /** Adds a kind 9 chat message from [sender], tagged with its turn when there is one. */
        fun chat(
            sender: String,
            text: String,
            turn: String?,
        ): Int = add(sender, 9uL, text, listOfNotNull(turn?.let { listOf("turn", it) }), markdownDocument(text), null)

        /** Appends a projected row with the next ID and timestamp, sent by the viewer or received from others. */
        private fun add(
            sender: String,
            kind: ULong,
            text: String,
            tags: List<List<String>>,
            document: MarkdownDocumentFfi,
            item: AgentItemFfi?,
        ): Int {
            val record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = "%064x".format(next),
                    direction = if (sender == VIEWER_ID) "sent" else "received",
                    groupIdHex = GROUP_ID,
                    sender = sender,
                    plaintext = text,
                    contentTokens = document,
                    kind = kind,
                    tags = tags.map { MessageTagFfi(it) },
                    sticker = null,
                    sourceEpoch = 1uL,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = BASE_TIME + next.toULong(),
                    receivedAt = BASE_TIME + next.toULong(),
                )
            val projected = projectedTimelineMessage(record)
            rows +=
                projected.copy(
                    status = if (sender == VIEWER_ID) MessageStatus.Sent else MessageStatus.Received,
                    projected = projected.projected?.copy(agentItem = item),
                )
            next += 1
            return rows.lastIndex
        }
    }

    /** A Markdown document holding [text] as one plain paragraph, or nothing when it is empty. */
    private fun plainDocument(text: String) =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks =
                if (text.isEmpty()) {
                    emptyList()
                } else {
                    listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text))))
                },
        )

    /** Enough Markdown for the recorded replies: paragraphs with `code` and **bold**, and fenced blocks. */
    private fun markdownDocument(text: String): MarkdownDocumentFfi {
        val blocks = mutableListOf<MarkdownBlockFfi>()
        val parts = text.trim().split("```")
        parts.forEachIndexed { index, part ->
            if (index % 2 == 1) {
                val info = part.substringBefore('\n')
                val code = part.substringAfter('\n').trimEnd() + "\n"
                blocks += MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, info, code)
            } else {
                part.split("\n\n").map(String::trim).filter(String::isNotEmpty).forEach { paragraph ->
                    blocks += MarkdownBlockFfi.Paragraph(inlines(paragraph.replace("\n", " ")))
                }
            }
        }
        return MarkdownDocumentFfi(truncated = false, blankLinesBefore = byteArrayOf(), blocks = blocks)
    }

    /** Splits [text] into plain, `code` and **bold** inlines. */
    private fun inlines(text: String): List<MarkdownInlineFfi> {
        val result = mutableListOf<MarkdownInlineFfi>()
        var last = 0
        INLINE.findAll(text).forEach { match ->
            if (match.range.first > last) result += MarkdownInlineFfi.Text(text.substring(last, match.range.first))
            val token = match.value
            result +=
                if (token.startsWith("`")) {
                    MarkdownInlineFfi.Code(token.trim('`'))
                } else {
                    MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text(token.removeSurrounding("**"))))
                }
            last = match.range.last + 1
        }
        if (last < text.length) result += MarkdownInlineFfi.Text(text.substring(last))
        return result
    }

    private val INLINE = Regex("`[^`]+`|\\*\\*[^*]+\\*\\*")
    private const val BASE_TIME = 1_795_000_000uL
}
