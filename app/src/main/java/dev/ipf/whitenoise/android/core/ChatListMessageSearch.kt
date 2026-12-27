package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.search.GlobalSearchEpochBounds
import java.util.Locale

/**
 * Decides which local timeline records match the query and its sender, date and content filters, and builds the
 * snippet with a highlight range that shows why a message matched.
 *
 * No Marmot/FFI, Android, or Compose types are referenced here on purpose -- everything is plain Kotlin so it can
 * be unit-tested directly. Global message results and in-chat search feed it records read from the
 * `timelineMessages` FFI query.
 */
object ChatListMessageSearch {
    // Kinds whose plaintext body is user-authored conversation text and is
    // therefore searchable. Per the issue's scope decision: kind:1 (legacy
    // note), kind:9 (chat), kind:1209 (agent stream final), plus kind:1111
    // thread messages MDK places under a parent ([isThreadMessage]). Everything
    // else -- reactions (7), deletes (5), edits (1009), group-system events
    // (1210) and a kind 1111 without a parent -- is excluded so search never
    // matches on machine-authored content or raw JSON the user never typed.
    private val SearchableBodyKinds: Set<ULong> = setOf(1uL, 9uL, 1209uL)

    /** Whether records of [kind] are user-authored conversation text that search can list, thread messages included. */
    fun isSearchableKind(
        kind: ULong,
        inThread: Boolean = false,
    ): Boolean = kind in SearchableBodyKinds || isThreadMessage(kind, inThread)

    /**
     * Whether a timeline record's body is eligible to match a chat-list
     * query. Deleted messages are skipped -- their plaintext is gone and a
     * "deleted message" tombstone has no body to search.
     */
    fun isSearchableBody(
        kind: ULong,
        deleted: Boolean,
        plaintext: String,
    ): Boolean = !deleted && kind in SearchableBodyKinds && plaintext.isNotBlank()

    /**
     * Case-insensitive, trimmed needle match against a whitespace-normalized
     * body, aligned with the title/preview match's substring semantics.
     * Returns false for a blank needle so callers don't have to pre-check.
     *
     * Collapsing whitespace cannot create or remove a match for a single word. The body is therefore normalized only
     * for a phrase, and only when it holds the phrase's first word. [normalizeBody] is replaced only by tests.
     */
    fun bodyMatches(
        plaintext: String,
        ciNeedle: String,
        scanLimit: Int = BODY_SEARCH_SCAN_LIMIT,
        normalizeBody: (String) -> String = ::normalizeWhitespace,
    ): Boolean {
        val normalizedNeedle = normalizeWhitespace(ciNeedle)
        if (normalizedNeedle.isEmpty()) return false
        val scanned = plaintext.take(scanLimit)
        val firstWord = normalizedNeedle.substringBefore(' ')
        if (!scanned.contains(firstWord, ignoreCase = true)) return false
        return firstWord == normalizedNeedle || normalizeBody(scanned).contains(normalizedNeedle, ignoreCase = true)
    }

    /**
     * Build the snippet to show under a matched message. Centers a window of
     * up to [maxLength] characters on the first occurrence of the needle so
     * the match is visible even in a long message, collapsing internal
     * whitespace/newlines to single spaces (a chat-list row is single-line).
     * Adds a leading/trailing ellipsis when the window is clipped from the
     * original body.
     *
     * If the left edge cuts through a mention in [allowedMentionBech32s], extend
     * the window by the missing part so its display label can replace the token.
     * An empty set disables extension. A null set allows complete picker-shaped
     * tokens when parsed references are unavailable.
     *
     * Returns the snippet text plus the [SnippetHighlight.highlightStart] /
     * [SnippetHighlight.highlightEnd] range (in snippet coordinates) of the
     * matched needle, or null when the needle isn't present in the body.
     */
    fun buildSnippet(
        plaintext: String,
        needle: String,
        maxLength: Int = DEFAULT_SNIPPET_LENGTH,
        allowedMentionBech32s: Set<String>? = emptySet(),
    ): SnippetHighlight? {
        if (needle.isEmpty()) return null
        // Collapse runs of whitespace (incl. newlines) to single spaces before
        // locating the needle, so the index we compute lines up with the
        // single-line snippet the UI renders. Don't trim mid-string -- only the
        // window edges get ellipsized.
        val normalized = normalizeSearchBody(plaintext)
        val normalizedNeedle = normalizeWhitespace(needle)
        if (normalizedNeedle.isEmpty()) return null
        val matchStart = normalized.indexOf(normalizedNeedle, ignoreCase = true)
        if (matchStart < 0) return null
        val matchEnd = matchStart + normalizedNeedle.length

        // No clipping needed: short body fits whole.
        if (normalized.length <= maxLength) {
            return SnippetHighlight(
                text = normalized,
                highlightStart = matchStart,
                highlightEnd = matchEnd,
            )
        }

        // Center the window on the match. Reserve room around the needle; if
        // the needle itself is longer than the window, anchor at its start.
        val needleLen = matchEnd - matchStart
        val slack = (maxLength - needleLen).coerceAtLeast(0)
        var windowStart = (matchStart - slack / 2).coerceAtLeast(0)
        var windowEnd = (windowStart + maxLength).coerceAtMost(normalized.length)
        // Pull the window left if we hit the right edge with room to spare on
        // the left, so we use the full budget.
        windowStart = (windowEnd - maxLength).coerceAtLeast(0)
        windowEnd = (windowStart + maxLength).coerceAtMost(normalized.length)
        windowStart = mentionSafeWindowStart(normalized, windowStart, allowedMentionBech32s)
        // Don't slice through a surrogate pair at either edge — a half pair
        // renders as U+FFFD in the snippet. Mirror MarkdownRenderer.previewSafeEnd.
        if (windowStart > 0 && Character.isLowSurrogate(normalized[windowStart])) windowStart++
        if (windowEnd > windowStart && Character.isHighSurrogate(normalized[windowEnd - 1])) windowEnd--

        val clippedLeft = windowStart > 0
        val clippedRight = windowEnd < normalized.length
        val core = normalized.substring(windowStart, windowEnd)
        val prefix = if (clippedLeft) ELLIPSIS else ""
        val suffix = if (clippedRight) ELLIPSIS else ""
        val text = prefix + core + suffix

        // Re-locate the highlight in snippet coordinates: the needle moved by
        // (prefix length - windowStart). Clamp into the snippet in case the
        // match sits right at a clipped edge.
        val shift = prefix.length - windowStart
        val hlStart = (matchStart + shift).coerceIn(0, text.length)
        val hlEnd = (matchEnd + shift).coerceIn(hlStart, text.length)
        return SnippetHighlight(
            text = text,
            highlightStart = hlStart,
            highlightEnd = hlEnd,
        )
    }

    /** Moves a left edge inside a complete mention to its start, without moving the match or the right edge. */
    private fun mentionSafeWindowStart(
        text: String,
        windowStart: Int,
        allowedMentionBech32s: Set<String>?,
    ): Int {
        if (windowStart == 0 || allowedMentionBech32s?.isEmpty() == true) return windowStart
        val mentionStart = text.lastIndexOf('@', windowStart - 1)
        if (mentionStart < 0 || windowStart - mentionStart > CANONICAL_NPUB_LENGTH) return windowStart
        if (mentionStart > 0 && !text[mentionStart - 1].isWhitespace()) return windowStart
        val mentionEnd = mentionChipEndAt(text, mentionStart)
        if (mentionEnd <= windowStart || mentionEnd - mentionStart != CANONICAL_NPUB_LENGTH + 1) return windowStart
        if (allowedMentionBech32s != null && text.substring(mentionStart + 1, mentionEnd) !in allowedMentionBech32s) {
            return windowStart
        }
        return mentionStart
    }

    private fun normalizeSearchBody(value: String): String = normalizeWhitespace(value.take(BODY_SEARCH_SCAN_LIMIT))

    private fun normalizeWhitespace(value: String): String = WHITESPACE_RUN.replace(value, " ").trim()

    /**
     * The minimal view of a timeline record this object needs to pick a body
     * match. Mirrors the relevant `TimelineMessageRecordFfi` fields so the
     * selection logic can be unit-tested without the FFI type.
     */
    interface SearchableRecord {
        val kind: ULong
        val deleted: Boolean
        val plaintext: String
        val messageIdHex: String
        val timelineAt: ULong

        /** Author account hex, matched case-insensitively against a sender filter. */
        val sender: String
            get() = ""

        /** MIME types of the attached media, one per attachment. */
        val mediaTypes: List<String>
            get() = emptyList()

        /** Human labels for the attachments (file name, else MIME type) for needle-less snippets. */
        val mediaLabels: List<String>
            get() = emptyList()

        /** Display names of accepted attachments. An unnamed attachment supplies no filename match. */
        val attachmentNames: List<String>
            get() = emptyList()

        /** Canonical targets when native tokens describe the displayed body. */
        val webLinks: List<String>?
            get() = null

        /** Whether the displayed body contains a web link. */
        val hasWebLinks: Boolean
            get() = webLinks?.isNotEmpty() ?: MESSAGE_SEARCH_LINK.containsMatchIn(plaintext)

        /** Whether MDK placed the row in a NIP-22 thread (its projected `thread` is set). */
        val inThread: Boolean
            get() = false

        /** Whether the body holds the lowercase [ciNeedle], also across collapsed whitespace on request. */
        fun bodyContains(
            ciNeedle: String,
            normalizeWhitespace: Boolean,
        ): Boolean =
            searchTextContains(plaintext, ciNeedle) ||
                (normalizeWhitespace && bodyMatches(plaintext, ciNeedle, Int.MAX_VALUE))
    }

    /**
     * A row counts when it passes the filters and its body or an accepted attachment's name matches the needle.
     * A filter-only search accepts rows with either a body or an attachment.
     */
    fun isEligibleMatch(
        record: SearchableRecord,
        ciNeedle: String,
        constraints: MessageSearchConstraints? = null,
        normalizeBodyWhitespace: Boolean = false,
    ): Boolean =
        !record.deleted &&
            isSearchableKind(record.kind, record.inThread) &&
            matchesNeedle(record, ciNeedle, normalizeBodyWhitespace) &&
            (constraints == null || constraints.matches(record))

    /** Match the visible body, accepted attachment names, or canonical web destinations. */
    private fun matchesNeedle(
        record: SearchableRecord,
        ciNeedle: String,
        normalizeBodyWhitespace: Boolean,
    ): Boolean {
        if (ciNeedle.isEmpty()) return record.plaintext.isNotBlank() || record.mediaTypes.isNotEmpty()
        return record.bodyContains(ciNeedle, normalizeBodyWhitespace) ||
            record.attachmentNames.any { searchTextContains(it, ciNeedle) } ||
            record.webLinks.orEmpty().any { searchTextContains(it, ciNeedle) }
    }

    /** Snippet for a filter-only match: the leading body text, else the first attachment label. */
    fun buildFilteredSnippet(
        plaintext: String,
        mediaLabels: List<String>,
        maxLength: Int = DEFAULT_SNIPPET_LENGTH,
    ): SnippetHighlight? {
        val body = normalizeSearchBody(plaintext)
        val text =
            body.ifBlank { mediaLabels.firstOrNull { it.isNotBlank() }?.let(::normalizeWhitespace).orEmpty() }
        return when {
            text.isBlank() -> null
            text.length <= maxLength -> SnippetHighlight(text, 0, 0)
            else -> {
                val end = if (Character.isHighSurrogate(text[maxLength - 1])) maxLength - 1 else maxLength
                SnippetHighlight(text.substring(0, end) + ELLIPSIS, 0, 0)
            }
        }
    }

    const val DEFAULT_SNIPPET_LENGTH: Int = 80
    private const val BODY_SEARCH_SCAN_LIMIT = 4096
    private const val ELLIPSIS = "\u2026"
    private val WHITESPACE_RUN = Regex("\\s+")
}

/**
 * A snippet plus the [highlightStart], [highlightEnd) range of the matched
 * needle within [text]. Range is always a valid substring of [text].
 */
data class SnippetHighlight(
    val text: String,
    val highlightStart: Int,
    val highlightEnd: Int,
)

/**
 * Message-level constraints of the prototype's Senders, Date and Content filters, evaluated
 * client-side over the engine's timeline rows. AND across categories, OR within one.
 */
data class MessageSearchConstraints(
    val senderIds: Set<String> = emptySet(),
    val dateBounds: GlobalSearchEpochBounds? = null,
    val contentKinds: Set<GlobalSearchContentKind> = emptySet(),
) {
    val isActive: Boolean
        get() = senderIds.isNotEmpty() || dateBounds != null || contentKinds.isNotEmpty()

    /** AND across the sender, date and content categories; OR within each. */
    fun matches(record: ChatListMessageSearch.SearchableRecord): Boolean =
        (senderIds.isEmpty() || record.sender.lowercase(Locale.ROOT) in senderIds) &&
            (dateBounds == null || dateBounds.containsUnixSeconds(record.timelineAt)) &&
            (
                contentKinds.isEmpty() ||
                    messageSearchContentKinds(
                        record.plaintext,
                        record.mediaTypes,
                        hasWebLinks = GlobalSearchContentKind.LINKS in contentKinds && record.hasWebLinks,
                    ).any { it in contentKinds }
            )

    /**
     * Whether a unix-second timeline stamp falls inside these millisecond bounds. Stamps past 9999-12-31 match no
     * date, and the bound keeps the millisecond product from wrapping into a selected range.
     */
    private fun GlobalSearchEpochBounds.containsUnixSeconds(seconds: ULong): Boolean {
        val millis = IdentityFormatter.epochMillis(seconds) ?: return false
        return millis >= startEpochMillisInclusive && millis < endEpochMillisExclusive
    }
}

private val MESSAGE_SEARCH_LINK = Regex("(?i)(https?://|www\\.)\\S+")

/** Literal substring matching uses the same Unicode lowercase rule as MDK's timeline query. */
internal fun searchTextContains(
    text: String,
    lowerNeedle: String,
): Boolean = lowerNeedle.isNotEmpty() && text.lowercase(Locale.ROOT).contains(lowerNeedle)

/** Search content classes for the displayed body and accepted attachments. */
fun messageSearchContentKinds(
    plaintext: String,
    mediaTypes: List<String>,
    hasWebLinks: Boolean = MESSAGE_SEARCH_LINK.containsMatchIn(plaintext),
): Set<GlobalSearchContentKind> =
    buildSet {
        if (plaintext.isNotBlank()) add(GlobalSearchContentKind.TEXT)
        if (hasWebLinks) add(GlobalSearchContentKind.LINKS)
        if (mediaTypes.isNotEmpty()) add(GlobalSearchContentKind.ANY_ATTACHMENT)
        mediaTypes.forEach { type ->
            when {
                type.startsWith("image/", ignoreCase = true) || type.startsWith("video/", ignoreCase = true) ->
                    add(GlobalSearchContentKind.IMAGES_VIDEO)
                type.startsWith("audio/", ignoreCase = true) -> add(GlobalSearchContentKind.VOICE_AUDIO)
                else -> add(GlobalSearchContentKind.FILES_DOCUMENTS)
            }
        }
    }
