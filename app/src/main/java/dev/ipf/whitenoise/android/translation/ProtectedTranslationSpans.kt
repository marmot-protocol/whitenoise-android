package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.core.OutgoingSecretDetector

/**
 * Text a translation engine must never see or alter: profile mentions, Nostr references, private key material
 * (`nsec1`/`ncryptsec1`), links, code and emoji shortcodes. Engines mangle or "translate" syntax tokens and must
 * never receive Nostr private keys across the AIDL boundary.
 */
private val PROTECTED_SPAN =
    Regex(
        listOf(
            // Fenced and inline code.
            "```[\\s\\S]*?```",
            "`[^`\\n]+`",
            // Profile and event references, written bare, as `@npub…` or as `nostr:` URIs (with relay hints).
            "(?:@|nostr:)(?:npub1|nprofile1|note1|nevent1|naddr1)[0-9a-z]+(?:\\?relay=[^\\s]+)?",
            "\\bnpub1[0-9a-z]{58}\\b",
            // Web links and bare URIs.
            "(?:https?|wss?)://[^\\s<>]+",
            // Emoji shortcodes, which resolve against the sender's library by exact name.
            ":[A-Za-z0-9_+-]{2,}:",
        ).joinToString("|"),
        RegexOption.IGNORE_CASE,
    )

private const val PLACEHOLDER_PREFIX = "ZQ"
private const val PLACEHOLDER_SUFFIX = "Z"
private val PLACEHOLDER = Regex("$PLACEHOLDER_PREFIX\\s?(\\d+)\\s?$PLACEHOLDER_SUFFIX", RegexOption.IGNORE_CASE)

/** [text] with each protected span swapped for a placeholder, and the spans in placeholder order. */
internal class ProtectedTranslationText(
    val masked: String,
    val spans: List<String>,
) {
    /** Puts every span back, or returns null when the engine dropped, duplicated or invented a placeholder. */
    fun restore(translated: String): String? {
        val seen = mutableSetOf<Int>()
        var valid = true
        val restored =
            PLACEHOLDER.replace(translated) { match ->
                val index = match.groupValues[1].toIntOrNull()
                if (index == null || index !in spans.indices || !seen.add(index)) {
                    valid = false
                    match.value
                } else {
                    spans[index]
                }
            }
        return restored.takeIf { valid && seen.size == spans.size }
    }

    /** Whether nothing but protected spans and whitespace remains, so there is nothing to translate. */
    val hasNoTranslatableText: Boolean
        get() = PLACEHOLDER.replace(masked, "").isBlank()
}

internal fun protectTranslationSpans(
    text: String,
    ranges: List<IntRange> = protectedSpanRanges(text),
): ProtectedTranslationText {
    if (ranges.isEmpty()) return ProtectedTranslationText(text, emptyList())
    val spans = ArrayList<String>(ranges.size)
    val masked =
        buildString(text.length) {
            var cursor = 0
            for (range in ranges) {
                append(text, cursor, range.first)
                spans += text.substring(range.first, range.last + 1)
                append(PLACEHOLDER_PREFIX)
                append(spans.lastIndex)
                append(PLACEHOLDER_SUFFIX)
                cursor = range.last + 1
            }
            append(text, cursor, text.length)
        }
    return ProtectedTranslationText(masked, spans)
}

/**
 * Translates [text] so protected spans come back byte for byte and never reach the translation engine. The whole
 * text is translated with placeholders so word order can adapt around them. If placeholders exceed [inputLimit]
 * or do not all come back exactly once, the prose between spans is translated piece by piece instead.
 */
internal suspend fun translateKeepingProtectedSpans(
    text: String,
    inputLimit: Int? = null,
    translate: suspend (String) -> String,
): String {
    val ranges = protectedSpanRanges(text)
    val protected = protectTranslationSpans(text, ranges)
    return when {
        protected.spans.isEmpty() -> translate(text)
        protected.hasNoTranslatableText -> text
        inputLimit != null && text.length <= inputLimit && protected.masked.length > inputLimit ->
            translateAroundSpans(text, ranges, translate)
        else -> protected.restore(translate(protected.masked)) ?: translateAroundSpans(text, ranges, translate)
    }
}

/** Collects and merges syntax spans and detected Nostr secret ranges in ascending start order. */
private fun protectedSpanRanges(text: String): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    for (match in PROTECTED_SPAN.findAll(text)) {
        ranges += match.range
    }
    ranges += OutgoingSecretDetector.secretRanges(text)
    if (ranges.size <= 1) return ranges
    ranges.sortWith(compareBy<IntRange> { it.first }.thenBy { it.last })
    val merged = ArrayList<IntRange>(ranges.size)
    var current = ranges[0]
    for (index in 1 until ranges.size) {
        val next = ranges[index]
        if (next.first <= current.last) {
            if (next.last > current.last) current = current.first..next.last
        } else {
            merged += current
            current = next
        }
    }
    merged += current
    return merged
}

private suspend fun translateAroundSpans(
    text: String,
    ranges: List<IntRange>,
    translate: suspend (String) -> String,
): String =
    buildString {
        var cursor = 0
        for (range in ranges) {
            append(translatePiece(text.substring(cursor, range.first), translate))
            append(text, range.first, range.last + 1)
            cursor = range.last + 1
        }
        append(translatePiece(text.substring(cursor), translate))
    }

/** Translates the words in one piece and keeps its surrounding whitespace, so spans stay where they were. */
private suspend fun translatePiece(
    piece: String,
    translate: suspend (String) -> String,
): String {
    if (piece.isBlank()) return piece
    val lead = piece.takeWhile(Char::isWhitespace)
    val trail = piece.takeLastWhile(Char::isWhitespace)
    return lead + translate(piece.trim()) + trail
}
