package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_AGENT_TOOL_CHANGES = 64
internal const val MAX_AGENT_APPROVAL_CHOICES = 16
internal const val MAX_AGENT_QUESTIONS = 20
internal const val MAX_AGENT_QUESTION_OPTIONS = 32
internal const val MAX_AGENT_PLAN_ENTRIES = 100
internal const val MAX_AGENT_SESSION_SETTINGS = 32
internal const val MAX_AGENT_SETTING_OPTIONS = 64
internal const val MAX_AGENT_SESSION_ACTIONS = 32
internal const val MAX_AGENT_RIGHT_MEMBERS = 256
internal const val MAX_AGENT_ITEM_CUTS = 16

internal const val MAX_AGENT_ID_LENGTH = 256
internal const val MAX_AGENT_SHORT_TEXT_LENGTH = 128
internal const val MAX_AGENT_LABEL_LENGTH = 256
internal const val MAX_AGENT_PATH_LENGTH = 1_024
internal const val MAX_AGENT_BODY_TEXT_LENGTH = 65_536
internal const val MAX_AGENT_LARGE_TEXT_LENGTH = 65_536
internal const val MAX_AGENT_OUTPUT_TEXT_LENGTH = 65_536

/** Result of sanitizing a bounded text field, recording whether capping truncated its content. */
internal data class SanitizedText(
    val text: String,
    val truncated: Boolean,
)

/**
 * Sanitizes and bounds untrusted Kind-1201 agent text fields before they reach Compose UI cards.
 * Strips bidi overrides, invisible format/tag characters, unsafe control characters, and combining-mark
 * floods while preserving safe newlines and tabs for multi-line content.
 */
internal object AgentItemSanitizer {
    /** Sanitizes a single-line display field (titles, labels, headers, paths) and caps its code points. */
    fun singleLine(
        raw: String,
        maxLength: Int,
    ): String = singleLineResult(raw, maxLength).text

    /** Sanitizes a single-line display field and records whether capping truncated its content. */
    fun singleLineResult(
        raw: String,
        maxLength: Int,
    ): SanitizedText {
        val stripped = ProfileSanitizer.stripUnsafe(raw)
        val flattened =
            buildString(stripped.length) {
                for (ch in stripped) {
                    append(if (ch == '\r' || ch == '\n' || ch == '\t') ' ' else ch)
                }
            }.trim()
        val truncated =
            if (maxLength <= 0) {
                flattened.isNotEmpty()
            } else {
                flattened.codePointCount(0, flattened.length) > maxLength
            }
        return SanitizedText(text = capWithEllipsis(flattened, maxLength), truncated = truncated)
    }

    /** Sanitizes a nullable single-line display field, returning null when blank after cleaning. */
    fun singleLineOrNull(
        raw: String?,
        maxLength: Int,
    ): String? = raw?.let { singleLine(it, maxLength) }?.takeIf(String::isNotEmpty)

    /**
     * Sanitizes a wire setting option or value by removing unsafe control/bidi characters and capping length while
     * preserving significant leading or trailing spaces so distinct tokens (such as folder paths) stay intact.
     */
    fun wireValueOrNull(
        raw: String?,
        maxLength: Int,
    ): String? {
        if (raw.isNullOrEmpty()) return null
        val stripped = ProfileSanitizer.stripUnsafe(raw)
        val flattened =
            buildString(stripped.length) {
                for (ch in stripped) {
                    append(if (ch == '\r' || ch == '\n' || ch == '\t') ' ' else ch)
                }
            }
        return flattened.takeIf(String::isNotBlank)?.let { capWithEllipsis(it, maxLength) }
    }

    /** Sanitizes a multi-line body field (prose, prompts, commands, diffs, output), keeping safe newlines. */
    fun multiline(
        raw: String,
        maxLength: Int,
    ): String {
        val cleaned =
            ProfileSanitizer
                .stripUnsafe(raw)
                .replace("\r\n", "\n")
                .replace('\r', '\n')
        return capWithEllipsis(cleaned, maxLength)
    }

    /** Sanitizes a nullable multi-line body field, returning null when empty after cleaning. */
    fun multilineOrNull(
        raw: String?,
        maxLength: Int,
    ): String? = raw?.let { multiline(it, maxLength) }?.takeIf(String::isNotEmpty)

    /** Sanitizes and bounds a wire identifier so fallback rendering cannot carry bidi or control characters. */
    fun identifierOrNull(raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        val cleaned =
            ProfileSanitizer
                .stripUnsafe(raw)
                .filterNot { it == '\r' || it == '\n' || it == '\t' }
                .trim()
        return cleaned.takeIf(String::isNotEmpty)?.let { ProfileSanitizer.safeTake(it, MAX_AGENT_ID_LENGTH) }
    }

    private fun capWithEllipsis(
        value: String,
        maxLength: Int,
    ): String =
        when {
            maxLength <= 0 -> ""
            value.codePointCount(0, value.length) > maxLength -> ProfileSanitizer.safeTake(value, maxLength - 1) + "…"
            else -> value
        }
}

/** Lazily yields the array's object elements, skipping non-objects, or an empty sequence for a missing array. */
internal fun JSONArray?.objectSequence(): Sequence<JSONObject> {
    val array = this ?: return emptySequence()
    return (0 until array.length()).asSequence().mapNotNull(array::optJSONObject)
}

/** Lazily yields the array's non-empty string elements, or an empty sequence for a missing array. */
internal fun JSONArray?.stringSequence(): Sequence<String> {
    val array = this ?: return emptySequence()
    return (0 until array.length()).asSequence().mapNotNull { index ->
        array.optString(index).takeIf(String::isNotEmpty)
    }
}

/** Returns the field's string value, or null when it is absent, JSON null or empty. */
internal fun JSONObject.stringOrNull(name: String): String? {
    val present = has(name) && !isNull(name)
    return optString(name).takeIf { present && it.isNotEmpty() }
}

/** Returns the field as a Long when it is a JSON number, otherwise null. */
internal fun JSONObject.longOrNull(name: String): Long? {
    val present = has(name) && !isNull(name)
    return (opt(name) as? Number)?.toLong()?.takeIf { present }
}
