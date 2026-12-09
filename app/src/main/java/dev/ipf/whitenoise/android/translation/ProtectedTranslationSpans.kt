package dev.ipf.whitenoise.android.translation

/**
 * Text a translation engine must hand back untouched: profile mentions, Nostr references, links, code and
 * emoji shortcodes. Engines mangle or "translate" these (an `@npub1…` comes back with altered characters),
 * which breaks the mention, link or shortcode the message was written with.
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

internal fun protectTranslationSpans(text: String): ProtectedTranslationText {
    val spans = mutableListOf<String>()
    val masked =
        PROTECTED_SPAN.replace(text) { match ->
            spans += match.value
            "$PLACEHOLDER_PREFIX${spans.lastIndex}$PLACEHOLDER_SUFFIX"
        }
    return ProtectedTranslationText(masked, spans)
}

/**
 * Translates [text] so protected spans come back byte for byte. The whole text is translated with placeholders
 * so word order can adapt around them; if the engine does not return every placeholder exactly once, the
 * prose between spans is translated piece by piece instead.
 */
internal suspend fun translateKeepingProtectedSpans(
    text: String,
    translate: suspend (String) -> String,
): String {
    val protected = protectTranslationSpans(text)
    return when {
        protected.spans.isEmpty() -> translate(text)
        protected.hasNoTranslatableText -> text
        else -> protected.restore(translate(protected.masked)) ?: translateAroundSpans(text, translate)
    }
}

private suspend fun translateAroundSpans(
    text: String,
    translate: suspend (String) -> String,
): String =
    buildString {
        var cursor = 0
        for (match in PROTECTED_SPAN.findAll(text)) {
            append(translatePiece(text.substring(cursor, match.range.first), translate))
            append(match.value)
            cursor = match.range.last + 1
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
