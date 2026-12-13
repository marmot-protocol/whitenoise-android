package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import java.util.Locale

private const val LEGACY_NOTE_KIND = 1uL
private const val AGENT_STREAM_FINAL_KIND = 1209uL
private const val MAX_LABEL_CHARS = 140
private const val MAX_DETAILS_CONTENT_CHARS = 4_000
private const val MAX_DETAILS_TAGS = 32
private const val MAX_TAG_NAME_CHARS = 48
private const val MAX_TAG_VALUE_CHARS = 240
private val LABEL_TAG_PRIORITY = listOf("title", "alt", "subject", "name", "summary")
private val BIDI_CONTROL_CHARS =
    setOf(
        '\u061C',
        '\u200E',
        '\u200F',
        '\u202A',
        '\u202B',
        '\u202C',
        '\u202D',
        '\u202E',
        '\u2066',
        '\u2067',
        '\u2068',
        '\u2069',
    )

/**
 * True for event kinds that have an ordinary chat-bubble presentation on the conversation timeline:
 * kind 9 chat messages, kind 1 legacy notes, kind 1209 agent-stream finals, kind 1068 polls, and
 * NIP-22 kind 1111 replies that MDK placed inside a thread.
 */
internal fun isSupportedConversationBubbleKind(
    kind: ULong,
    inThread: Boolean,
): Boolean =
    MessageProjector.isChatKind(kind) ||
        kind == LEGACY_NOTE_KIND ||
        kind == AGENT_STREAM_FINAL_KIND ||
        MessageProjector.isPollKind(kind) ||
        isThreadMessage(kind, inThread)

/** One inert, bounded key-value tag row extracted from an unsupported event record. */
internal data class UnsupportedEventTag(
    val name: String,
    val value: String,
)

/**
 * Bounded plain-text projection of an unfamiliar event received inside an encrypted chat (#5158).
 * Treats every field as inert data and performs no remote lookups, markdown parsing, or link actions.
 */
internal data class UnsupportedEventSummary(
    val kind: ULong,
    val label: String?,
    val detailsContent: String?,
    val detailsContentTruncated: Boolean,
    val tags: List<UnsupportedEventTag>,
    val omittedTagCount: Int,
)

/** Extracts bounded inert plain-text display fields from [record] for the unsupported-event fallback. */
internal fun summarizeUnsupportedEvent(record: AppMessageRecordFfi): UnsupportedEventSummary {
    val label = extractPreferredLabel(record.tags) ?: sanitizeSingleLine(record.plaintext, MAX_LABEL_CHARS)
    val sanitized = sanitizeMultiline(record.plaintext)
    val detailsContent =
        sanitized.text
            .takeIf(String::isNotEmpty)
            ?.let { if (sanitized.truncated) "$it…" else it }
    val allTags = record.tags.mapNotNull(::sanitizeTag)
    val shownTags = allTags.take(MAX_DETAILS_TAGS)
    return UnsupportedEventSummary(
        kind = record.kind,
        label = label,
        detailsContent = detailsContent,
        detailsContentTruncated = sanitized.truncated,
        tags = shownTags,
        omittedTagCount = (allTags.size - shownTags.size).coerceAtLeast(0),
    )
}

/** Formats an inert plain-text snapshot suitable for copying from the unsupported-event details sheet. */
internal fun formatUnsupportedEventDetailsForCopy(
    summary: UnsupportedEventSummary,
    eventIdHex: String,
    senderLabel: String,
): String =
    buildString {
        append("Kind: ")
        append(summary.kind)
        if (eventIdHex.isNotBlank()) {
            append("\nEvent ID: ")
            append(sanitizeSingleLine(eventIdHex, MAX_TAG_VALUE_CHARS).orEmpty())
        }
        if (senderLabel.isNotBlank()) {
            append("\nSender: ")
            append(sanitizeSingleLine(senderLabel, MAX_LABEL_CHARS).orEmpty())
        }
        summary.detailsContent?.let { content ->
            append("\n\nContent:\n")
            append(content)
        }
        if (summary.tags.isNotEmpty()) {
            append("\n\nTags:")
            summary.tags.forEach { tag ->
                append("\n")
                append(tag.name)
                if (tag.value.isNotEmpty()) {
                    append(": ")
                    append(tag.value)
                }
            }
        }
    }

private fun extractPreferredLabel(tags: List<MessageTagFfi>): String? {
    for (candidate in LABEL_TAG_PRIORITY) {
        val raw =
            tags
                .firstOrNull { tag ->
                    tag.values
                        .firstOrNull()
                        ?.trim()
                        ?.lowercase(Locale.ROOT) == candidate
                }?.values
                ?.getOrNull(1)
        val clean = raw?.let { sanitizeSingleLine(it, MAX_LABEL_CHARS) }
        if (clean != null) return clean
    }
    return null
}

private fun sanitizeTag(tag: MessageTagFfi): UnsupportedEventTag? {
    val name = tag.values.firstOrNull()?.let { sanitizeSingleLine(it, MAX_TAG_NAME_CHARS) } ?: return null
    val joinedValues =
        tag.values
            .drop(1)
            .mapNotNull { value -> sanitizeSingleLine(value, MAX_TAG_VALUE_CHARS) }
            .joinToString(" · ")
    val boundedValue =
        if (joinedValues.length > MAX_TAG_VALUE_CHARS) {
            joinedValues.take(MAX_TAG_VALUE_CHARS - 1).trimEnd() + "…"
        } else {
            joinedValues
        }
    return UnsupportedEventTag(name = name, value = boundedValue)
}

private fun sanitizeSingleLine(
    raw: String,
    maxLength: Int,
): String? {
    val builder = StringBuilder(raw.length.coerceAtMost(maxLength + 1))
    var pendingSpace = false
    for (ch in raw) {
        val skipped = ch in BIDI_CONTROL_CHARS || (ch.isISOControl() && !ch.isWhitespace())
        if (!skipped) {
            if (ch.isWhitespace()) {
                pendingSpace = builder.isNotEmpty()
            } else {
                if (pendingSpace) {
                    builder.append(' ')
                    pendingSpace = false
                }
                builder.append(ch)
                if (builder.length > maxLength) break
            }
        }
    }
    val text = builder.toString()
    return when {
        text.isEmpty() -> null
        text.length > maxLength -> text.take(maxLength - 1).trimEnd() + "…"
        else -> text
    }
}

private data class SanitizedMultiline(
    val text: String,
    val truncated: Boolean,
)

private fun sanitizeMultiline(raw: String): SanitizedMultiline {
    val builder = StringBuilder(raw.length.coerceAtMost(MAX_DETAILS_CONTENT_CHARS))
    var truncated = false
    for (ch in raw) {
        val allowed = ch == '\n' || ch == '\t' || (!ch.isISOControl() && ch !in BIDI_CONTROL_CHARS)
        if (allowed && (builder.isNotEmpty() || !ch.isWhitespace())) {
            if (builder.length < MAX_DETAILS_CONTENT_CHARS) {
                builder.append(if (ch == '\t') ' ' else ch)
            } else if (!ch.isWhitespace()) {
                truncated = true
                break
            }
        }
    }
    return SanitizedMultiline(text = builder.toString().trimEnd(), truncated = truncated)
}
