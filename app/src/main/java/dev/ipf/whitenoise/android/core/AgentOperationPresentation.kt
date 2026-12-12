package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi
import org.json.JSONArray
import org.json.JSONObject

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
private const val MAX_AGENT_OPERATION_ARGUMENTS_LENGTH = 8_192

/** Formats legacy kind-1202 tool arguments with the legacy 8,192-character display cap. */
internal fun formatAgentOperationArguments(argumentsJson: String): String =
    formatBoundedAgentJson(argumentsJson, MAX_AGENT_OPERATION_ARGUMENTS_LENGTH)

/** Formats current kind-1201 tool input JSON (already bounded by [AgentItemBodyParser]) without legacy truncation. */
internal fun formatAgentToolInputJson(inputJson: String): String = formatBoundedAgentJson(inputJson, maxLength = null)

private fun formatBoundedAgentJson(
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
                ?.let { sanitizeAgentOperationField(it, MAX_AGENT_OPERATION_ARGUMENTS_LENGTH) }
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
