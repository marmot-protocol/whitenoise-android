package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import org.json.JSONArray
import org.json.JSONObject

/**
 * Coarse category for the streaming-debug inline row; its label shows in the
 * debug chrome. The accent-color mapping is intentionally NOT here — this file
 * is pure Kotlin (no Compose) so it stays JVM-unit-testable; the Compose row
 * owns the category -> Color mapping.
 */
enum class MessageDebugCategory(
    val label: String,
) {
    UserVisible("user-visible"),
    AgentChrome("agent-chrome"),
    GroupSystem("group-system"),
    Control("control"),
    Unknown("unknown"),
}

/**
 * Debug-row presentation derived from a timeline record: a [category] label, a
 * [kindLabel] such as "kind 7 · reaction", a multi-line
 * [tagsSummary], and a kind-specific [detailText]. [isUserVisibleBubble] lets
 * the conversation skip debug rendering for ordinary chat bubbles even when
 * streaming debug is on.
 */
data class MessageDebugStyle(
    val category: MessageDebugCategory,
    val kindLabel: String,
    val tagsSummary: String,
    val detailText: String,
) {
    val isUserVisibleBubble: Boolean
        get() = category == MessageDebugCategory.UserVisible
}

/**
 * Which row a timeline record renders as. Group-system state-change rows
 * ([GroupSystem]) always render as their one-line summary — even in developer
 * mode the raw MLS dump is tucked behind a per-row tap, never the default
 * (#857). [AgentOperation] always renders as an expandable tool-call chip.
 * [AgentItem] renders an agent item (turn, tool, approval, question...) from MDK's projection,
 * falling back to a bubble when MDK could not read it.
 * [DebugRow] is reserved for the other non-user-visible signaling kinds
 * (reactions, deletes, unknown) when streaming debug is on;
 * [UnsupportedEvent] renders a compact labeled fallback for unfamiliar kinds
 * when streaming debug is off (#5158);
 * [Bubble] is the ordinary chat bubble.
 */
enum class TimelineRowKind {
    GroupSystem,
    AgentOperation,
    AgentItem,
    DebugRow,
    UnsupportedEvent,
    Bubble,
}

/**
 * Pure rendering decision for a non-synthetic timeline record, factored out of
 * the conversation Compose loop so the "group-system stays a one-line summary
 * even with debug on" invariant (#857) and unsupported-event fallback routing
 * (#5158) are JVM unit-testable. Dedicated group-system and agent-operation
 * rows are checked before the debug-row path.
 */
fun timelineRowKind(
    record: AppMessageRecordFfi,
    streamingDebugEnabled: Boolean,
    inThread: Boolean = false,
): TimelineRowKind =
    when {
        MessageProjector.isGroupSystem(record) -> TimelineRowKind.GroupSystem
        MessageProjector.isAgentOperation(record) -> TimelineRowKind.AgentOperation
        record.kind == AgentItemReader.ITEM_KIND -> TimelineRowKind.AgentItem
        MessageProjector.isPollKind(record.kind) -> TimelineRowKind.Bubble
        isSupportedConversationBubbleKind(record.kind, inThread) -> TimelineRowKind.Bubble
        streamingDebugEnabled -> TimelineRowKind.DebugRow
        MessageProjector.isControlMutationKind(record.kind) -> TimelineRowKind.Bubble
        else -> TimelineRowKind.UnsupportedEvent
    }

/**
 * Classifies a timeline [AppMessageRecordFfi] into a [MessageDebugStyle] for the
 * inline streaming-debug row. Pure projection over [MessageProjector] predicates,
 * dependency-free apart from android-bundled `org.json` for the JSON pretty
 * fallback (which is exercised on the JVM by the existing
 * `GroupSystemEventsTest`).
 */
object MessageDebugClassifier {
    fun debugStyle(record: AppMessageRecordFfi): MessageDebugStyle {
        val category = categoryOf(record)
        return MessageDebugStyle(
            category = category,
            kindLabel = "kind ${record.kind} · ${kindName(record)}",
            tagsSummary = tagsSummary(record),
            detailText = detailText(record),
        )
    }

    /** The debug category whose accent and label the row shows for [record]. */
    private fun categoryOf(record: AppMessageRecordFfi): MessageDebugCategory =
        when {
            // User-visible bubbles: plain chat / reply / media, including an agent's reply.
            MessageProjector.isChatKind(record.kind) -> MessageDebugCategory.UserVisible
            MessageProjector.isAgentOperation(record) -> MessageDebugCategory.AgentChrome
            MessageProjector.isGroupSystem(record) -> MessageDebugCategory.GroupSystem
            MessageProjector.isReaction(record) -> MessageDebugCategory.Control
            MessageProjector.isDelete(record) -> MessageDebugCategory.Control
            MessageProjector.isEdit(record) -> MessageDebugCategory.Control
            else -> MessageDebugCategory.Unknown
        }

    /** A short readable name for [record]'s event kind. */
    private fun kindName(record: AppMessageRecordFfi): String =
        when {
            MessageProjector.isChatKind(record.kind) -> "chat"
            MessageProjector.isAgentOperation(record) -> "agent-operation"
            MessageProjector.isGroupSystem(record) -> "group-system"
            MessageProjector.isReaction(record) -> "reaction"
            MessageProjector.isDelete(record) -> "delete"
            MessageProjector.isEdit(record) -> "edit"
            else -> "unknown"
        }

    private fun tagsSummary(record: AppMessageRecordFfi): String {
        if (record.tags.isEmpty()) return "tags: (none)"
        return "tags:\n" + record.tags.joinToString("\n") { it.values.joinToString(" ") }
    }

    /** The kind-specific detail line: delete or reaction targets, else the reply target and pretty body. */
    private fun detailText(record: AppMessageRecordFfi): String =
        when {
            MessageProjector.isDelete(record) -> {
                val targets = MessageProjector.deletedTargetMessageIds(record)
                if (targets.isEmpty()) "delete target: (none)" else "delete target: ${targets.joinToString(", ")}"
            }
            MessageProjector.isReaction(record) -> {
                val target = MessageProjector.replyTargetMessageId(record) ?: firstEventRef(record)
                val emoji = record.plaintext.ifBlank { "(none)" }
                "reaction target: ${target ?: "(none)"}\nemoji: $emoji"
            }
            else -> {
                val replyTarget = MessageProjector.replyTargetMessageId(record)
                val body = prettyBody(record)
                if (replyTarget != null) "reply target: $replyTarget\n$body" else body
            }
        }

    private fun firstEventRef(record: AppMessageRecordFfi): String? =
        record.tags
            .firstOrNull { it.values.firstOrNull() == "e" }
            ?.values
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }

    // Pretty-print the plaintext as JSON when it parses; otherwise return the
    // trimmed body verbatim (or "(empty)"). org.json is android-bundled and
    // resolves under the JVM unit-test classpath.
    private fun prettyBody(record: AppMessageRecordFfi): String {
        val trimmed = record.plaintext.trim()
        if (trimmed.isEmpty()) return "(empty)"
        return runCatching {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> trimmed
            }
        }.getOrDefault(trimmed)
    }
}

/**
 * Whether this installation sent the message. Only such a row has a local delivery state: MDK projects it before it
 * publishes and fills in its source event on delivery. A row this account wrote on another device, or one that
 * arrived in imported history, is received here and was never a local send, even without a source event.
 * [MessageProjector.isMine] answers authorship instead, which also covers the account's other devices.
 */
internal fun AppMessageRecordFfi.isSentFromThisDevice(): Boolean = direction == "sent"
