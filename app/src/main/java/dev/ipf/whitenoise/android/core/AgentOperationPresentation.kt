package dev.ipf.whitenoise.android.core

import android.icu.text.BreakIterator
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.PollProjectionFfi
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** UI-ready projection of a kind-1202 agent-operation payload. */
data class AgentOperationPresentation(
    val eventType: String?,
    val name: String?,
    val text: String,
    val preview: String?,
    val argumentsJson: String?,
    val status: String?,
    val ok: Boolean?,
    val durationMs: Long?,
) {
    /** Keeps the tool name out of the payload's width budget in the collapsed row. */
    val collapsedText: String
        get() = preview ?: text.ifBlank { name ?: eventType.orEmpty() }

    val canExpand: Boolean
        get() = text.isNotBlank() || preview != null || argumentsJson != null || ok != null || durationMs != null
}

// Tool arguments nest a few levels. Keep recursive JSON parsing within the UI thread's stack budget.
private const val MAX_AGENT_OPERATION_JSON_DEPTH = 64
private const val MAX_AGENT_OPERATION_EVENT_TYPE_LENGTH = 64
private const val MAX_AGENT_OPERATION_NAME_LENGTH = 128
private const val MAX_AGENT_OPERATION_STATUS_LENGTH = 64
private const val MAX_AGENT_OPERATION_PREVIEW_LENGTH = 280
private const val MAX_AGENT_OPERATION_TEXT_LENGTH = 4_096
private const val LEGACY_ARGS_MAX = 8_192

/** Formats legacy kind-1202 tool arguments with the legacy 8,192-character display cap. */
internal fun formatAgentOperationArguments(argumentsJson: String): String = formatJson(argumentsJson, LEGACY_ARGS_MAX)

/** Formats current kind-1201 tool input JSON (already bounded by [AgentItemBodyParser]) without legacy truncation. */
internal fun formatAgentToolInputJson(inputJson: String): String = formatJson(inputJson, maxLength = null)

private fun formatJson(
    rawJson: String,
    maxLength: Int?,
): String {
    val sanitized = sanitizeAgentOperationField(rawJson, maxLength)
    if (!GroupSystemEventJson.nestingWithin(sanitized, MAX_AGENT_OPERATION_JSON_DEPTH)) return sanitized
    return runCatching {
        val formatted =
            when (sanitized.firstOrNull { !it.isWhitespace() }) {
                '{' -> JSONObject(sanitized).toString(2)
                '[' -> JSONArray(sanitized).toString(2)
                else -> sanitized
            }
        sanitizeAgentOperationField(formatted, maxLength)
    }.getOrDefault(sanitized)
}

private fun sanitizeAgentOperationField(
    raw: String,
    maxLength: Int?,
): String {
    val cleaned = ProfileSanitizer.stripUnsafe(raw).trim()
    return if (maxLength != null) ProfileSanitizer.safeTake(cleaned, maxLength) else cleaned
}

object AgentOperationProjector {
    private const val OperationNameTag = "operation-name"
    private const val OperationStatusTag = "operation-status"
    private const val OperationTypeTag = "operation"

    fun project(record: AppMessageRecordFfi): AgentOperationPresentation? {
        if (!MessageProjector.isAgentOperation(record)) return null

        val payload =
            record.plaintext
                .takeIf { GroupSystemEventJson.nestingWithin(it, MAX_AGENT_OPERATION_JSON_DEPTH) }
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val eventType =
            (payload.stringOrNull("event_type") ?: record.tagValue(OperationTypeTag))
                ?.let { sanitizeAgentOperationField(it, MAX_AGENT_OPERATION_EVENT_TYPE_LENGTH) }
                ?.takeIf(String::isNotEmpty)
        val name =
            (payload.stringOrNull("name") ?: record.tagValue(OperationNameTag))
                ?.let { sanitizeAgentOperationField(it, MAX_AGENT_OPERATION_NAME_LENGTH) }
                ?.takeIf(String::isNotEmpty)
        val status =
            (payload.stringOrNull("status") ?: record.tagValue(OperationStatusTag))
                ?.let { sanitizeAgentOperationField(it, MAX_AGENT_OPERATION_STATUS_LENGTH) }
                ?.takeIf(String::isNotEmpty)
        val text =
            sanitizeAgentOperationField(
                payload.stringOrNull("text") ?: record.plaintext,
                MAX_AGENT_OPERATION_TEXT_LENGTH,
            )
        val preview =
            payload
                .stringOrNull("preview")
                ?.let { sanitizeAgentOperationField(it, MAX_AGENT_OPERATION_PREVIEW_LENGTH) }
                ?.takeIf(String::isNotEmpty)
        // Keep the collapsed projection cheap. Indentation is deferred until
        // the user expands the row instead of formatting every visible item.
        val argumentsJson =
            payload
                ?.optJSONObject("details")
                ?.jsonValueOrNull("args")
                ?.toString()
                ?.let { sanitizeAgentOperationField(it, LEGACY_ARGS_MAX) }
                ?.takeIf(String::isNotEmpty)
        val ok = payload?.jsonValueOrNull("ok") as? Boolean
        val durationMs = payload?.jsonValueOrNull("duration_ms")?.nonNegativeLongOrNull()

        return AgentOperationPresentation(
            eventType = eventType,
            name = name,
            text = text,
            preview = preview,
            argumentsJson = argumentsJson,
            status = status,
            ok = ok,
            durationMs = durationMs,
        )
    }

    private fun AppMessageRecordFfi.tagValue(name: String): String? =
        tags
            .firstOrNull { it.values.firstOrNull() == name }
            ?.values
            ?.getOrNull(1)
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun JSONObject?.stringOrNull(name: String): String? =
        this
            ?.jsonValueOrNull(name)
            ?.let { it as? String }
            ?.trim()
            ?.takeIf(String::isNotEmpty)

    private fun JSONObject.jsonValueOrNull(name: String): Any? = if (has(name) && !isNull(name)) opt(name) else null

    private fun Any.nonNegativeLongOrNull(): Long? =
        when (this) {
            is Number -> toLong()
            is String -> toLongOrNull()
            else -> null
        }?.takeIf { it >= 0L }
}

/**
 * Longest message text, in user-perceived characters, that other White Noise clients show in full.
 * Longer text is cut off on arrival without any sign, so Android refuses to send it rather than let
 * the recipient read a silently shortened message.
 */
internal const val MAX_OUTGOING_MESSAGE_CHARACTERS = 8_000

/**
 * Whether [text], exactly as it would be sent (mentions already expanded), is longer than
 * [MAX_OUTGOING_MESSAGE_CHARACTERS]. Characters are counted as grapheme clusters, so an emoji
 * sequence counts once, as it does where the limit is applied on receipt.
 */
internal fun exceedsOutgoingMessageLimit(text: String): Boolean {
    // A grapheme spans at least one UTF-16 unit, so short text never needs the iterator.
    if (text.length <= MAX_OUTGOING_MESSAGE_CHARACTERS) return false
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT).also { it.setText(text) }
    var count = 0
    while (count <= MAX_OUTGOING_MESSAGE_CHARACTERS && iterator.next() != BreakIterator.DONE) count += 1
    return count > MAX_OUTGOING_MESSAGE_CHARACTERS
}

private val PollFieldLineBreak = Regex("\\s*\\R\\s*")

/**
 * The readable plain text whole-message Copy puts on the clipboard for a poll: a localized heading carrying the
 * question, then each option label numbered in poll order. Pasting it anywhere, including another White Noise chat,
 * gives ordinary text, never a new poll.
 *
 * Only what the poll asks is copied. Tallies, voters, the local selection, the creator and the deadline belong to
 * the original group and stay out. A malformed projection (blank question, no options or a blank label) returns
 * null, so Copy offers nothing rather than the bare "Poll" label.
 */
internal fun pollCopyText(
    poll: PollProjectionFfi,
    copy: MessageTextCopy,
): String? {
    val fold = { s: String -> s.trim().replace(PollFieldLineBreak, " ") }
    val question = fold(poll.question)
    val labels = poll.options.map { fold(it.label) }
    if (question.isEmpty() || labels.isEmpty() || labels.any(String::isEmpty)) return null
    return buildString {
        append(copy.pollCopyHeading(question))
        labels.forEachIndexed { index, label ->
            append('\n').append(index + 1).append(". ").append(label)
        }
    }
}

/** Composer `:token` completion: find the token being typed and replace it with the chosen emoji. */
object ShortcodeComposer {
    private const val MIN_QUERY_LENGTH = 2
    private const val MAX_QUERY_LENGTH = 64

    /** An open `:token` spanning `[start, caret)` in the text, [query] being the part after the colon. */
    data class ActiveQuery(
        val start: Int,
        val query: String,
    )

    /** Text and caret after an insertion. */
    data class Insertion(
        val text: String,
        val selection: Int,
    )

    /**
     * The token directly before [caret]: a colon at the start of the text or after whitespace,
     * then 2–64 shortcode characters. A closing colon ends completion, as does `12:30`.
     */
    fun activeQuery(
        text: String,
        caret: Int,
    ): ActiveQuery? {
        if (caret !in 0..text.length) {
            return null
        }
        var start = caret
        while (start > 0 && isCodeChar(text[start - 1])) {
            start--
        }
        val colon = start - 1
        val opensWithColon = colon >= 0 && text[colon] == ':'
        val afterBoundary = colon <= 0 || text[colon - 1].isWhitespace()
        return ActiveQuery(colon, text.substring(start, caret)).takeIf {
            opensWithColon && afterBoundary && caret - start in MIN_QUERY_LENGTH..MAX_QUERY_LENGTH
        }
    }

    /** Replaces the open token with [emoji] followed by one space, reusing a space already there. */
    fun insert(
        text: String,
        active: ActiveQuery,
        caret: Int,
        emoji: String,
    ): Insertion {
        val rest = text.substring(caret)
        val replacement = if (rest.firstOrNull()?.isWhitespace() == true) emoji else "$emoji "
        return Insertion(text.substring(0, active.start) + replacement + rest, active.start + emoji.length + 1)
    }

    /** Shortcodes containing [query], ignoring case: prefix matches first, then the rest, each in given order. */
    fun matchingShortcodes(
        shortcodes: List<String>,
        query: String,
    ): List<String> {
        val needle = query.lowercase(Locale.ROOT)
        val matches = shortcodes.filter { it.trim(':').lowercase(Locale.ROOT).contains(needle) }
        val (prefix, rest) = matches.partition { it.trim(':').lowercase(Locale.ROOT).startsWith(needle) }
        return prefix + rest
    }

    private fun isCodeChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'
}

internal fun String.codePointBoundaryAtOrBefore(offset: Int): Int {
    val clamped = offset.coerceIn(0, length)
    return if (
        clamped in 1 until length &&
        Character.isHighSurrogate(this[clamped - 1]) &&
        Character.isLowSurrogate(this[clamped])
    ) {
        clamped - 1
    } else {
        clamped
    }
}

internal fun String.codePointBoundaryAtOrAfter(offset: Int): Int {
    val clamped = offset.coerceIn(0, length)
    return if (
        clamped in 1 until length &&
        Character.isHighSurrogate(this[clamped - 1]) &&
        Character.isLowSurrogate(this[clamped])
    ) {
        clamped + 1
    } else {
        clamped
    }
}

internal fun String.graphemeBoundaryAtOrBefore(offset: Int): Int {
    val clamped = offset.coerceIn(0, length)
    val iterator = graphemeBreakIterator()
    return if (iterator.isBoundary(clamped)) clamped else iterator.preceding(clamped).coerceAtLeast(0)
}

internal fun String.graphemeBoundaryAtOrAfter(offset: Int): Int {
    val clamped = offset.coerceIn(0, length)
    val iterator = graphemeBreakIterator()
    if (iterator.isBoundary(clamped)) return clamped
    return iterator.following(clamped).takeUnless { it == BreakIterator.DONE } ?: length
}

private fun String.graphemeBreakIterator() = BreakIterator.getCharacterInstance(Locale.ROOT).also { it.setText(this) }
