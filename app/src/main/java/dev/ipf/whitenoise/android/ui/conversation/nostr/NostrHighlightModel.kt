package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.isOpenableMarkdownLink
import java.net.URI
import java.util.Locale

internal const val KIND_HIGHLIGHT = 9_802

private const val MAX_ATTRIBUTED_AUTHORS = 4
private const val MAX_SOURCE_URL_LENGTH = 2_048
private const val MAX_EVENT_REF_LENGTH = 512
private const val HEX_PUBKEY_OR_EVENT_LENGTH = 64
private const val MAX_SOURCE_PATH_LENGTH = 48
private const val TAG_ROLE_INDEX = 3
private const val REPLACEABLE_KIND_MIN = 10_000
private const val REPLACEABLE_KIND_MAX = 19_999
private const val ADDRESSABLE_KIND_MIN = 30_000
private const val ADDRESSABLE_KIND_MAX = 39_999
private val HEX_64_REGEX = Regex("[0-9a-f]{$HEX_PUBKEY_OR_EVENT_LENGTH}")
private val ADDRESS_TAG_REGEX = Regex("^(\\d+):([0-9a-fA-F]{$HEX_PUBKEY_OR_EVENT_LENGTH}):(.*)$")
private val AUTHOR_ROLES = setOf("", "author", "editor")
private val DISALLOWED_CITATION_SCHEMES =
    setOf(
        "javascript:",
        "vbscript:",
        "data:",
        "blob:",
        "file:",
        "content:",
        "intent:",
        "about:",
        "tel:",
        "mailto:",
        "http:",
        "https:",
    )

/** Structured, plain-text NIP-84 highlight payload extracted from a verified kind 9802 event (#5168). */
internal data class NostrHighlightContent(
    val quote: String?,
    val quotePreview: String?,
    val context: String?,
    val comment: String?,
    val attributedPubkeys: List<String>,
    val sourceUrl: String?,
    val sourceUrlLabel: String?,
    val sourceEventRef: String?,
    val sourceEventLabel: String?,
    val sourceCitation: String? = null,
) {
    val hasReaderContent: Boolean
        get() =
            !quote.isNullOrBlank() ||
                !context.isNullOrBlank() ||
                !comment.isNullOrBlank() ||
                sourceUrl != null ||
                sourceEventRef != null ||
                sourceCitation != null ||
                attributedPubkeys.isNotEmpty()

    val cardPreviewQuote: String?
        get() =
            quotePreview
                ?: context?.safeExcerpt()?.takeIf(String::isNotBlank)
                ?: comment?.safeExcerpt()?.takeIf(String::isNotBlank)
}

/** Maps a verified kind 9802 event directly to its bounded, media-free card model. */
internal fun NostrEvent.toHighlightCardModel(rawJson: String? = null): NostrEventCardModel {
    val highlight = highlightContent()
    return NostrEventCardModel(
        kind = NostrEventCardKind.Highlight,
        eventIdHex = id,
        authorPubkeyHex = pubkey,
        createdAt = createdAt,
        eventKind = kind,
        title = null,
        summary = highlight.cardPreviewQuote.orEmpty(),
        metadata = emptyList(),
        readerBody = highlight.quote ?: highlight.context ?: highlight.comment,
        imageUrls = emptyList(),
        highlight = highlight,
        rawEventData = toRawData(rawJson = rawJson ?: toJson()),
    )
}

/** Extracts bounded plain-text NIP-84 fields, distinguishing declared sources/authors from mentions. */
internal fun NostrEvent.highlightContent(): NostrHighlightContent {
    val quote = content.safeReaderBody().takeIf(String::isNotBlank)
    val quotePreview = content.safeExcerpt().takeIf(String::isNotBlank)
    val context = firstTagValue("context")?.safeReaderBody()?.takeIf(String::isNotBlank)
    val comment = firstTagValue("comment")?.safeReaderBody()?.takeIf(String::isNotBlank)
    val (sourceUrl, sourceCitation) = extractHighlightUrlAndCitation(tags)
    val sourceEvent = extractHighlightSourceEvent(tags)
    return NostrHighlightContent(
        quote = quote,
        quotePreview = quotePreview,
        context = context,
        comment = comment,
        attributedPubkeys = extractHighlightAttributedPubkeys(tags),
        sourceUrl = sourceUrl,
        sourceUrlLabel = sourceUrl?.let(::formatSourceUrlLabel),
        sourceEventRef = sourceEvent?.first,
        sourceEventLabel = sourceEvent?.second,
        sourceCitation = sourceCitation,
    )
}

internal fun NostrHighlightContent.cardSourceLine(resolveAuthor: (String) -> String): String? {
    val authors =
        attributedPubkeys
            .map { pubkey -> resolveAuthor(pubkey).ifBlank { IdentityFormatter.short(pubkey) } }
            .distinct()
            .joinToString(", ")
            .takeIf(String::isNotBlank)
    val source = sourceUrlLabel ?: sourceEventLabel ?: sourceCitation
    return listOfNotNull(authors, source).joinToString(" · ").takeIf(String::isNotBlank)
}

private fun extractHighlightAttributedPubkeys(tags: List<List<String>>): List<String> =
    tags
        .asSequence()
        .filter { it.firstOrNull() == "p" }
        .filter { tag ->
            val trailing =
                tag
                    .takeIf { it.size > 2 }
                    ?.lastOrNull()
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
            val role =
                tag
                    .getOrNull(TAG_ROLE_INDEX)
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    .orEmpty()
            trailing != "mention" && role in AUTHOR_ROLES
        }.mapNotNull { tag ->
            tag
                .getOrNull(1)
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf(HEX_64_REGEX::matches)
        }.distinct()
        .take(MAX_ATTRIBUTED_AUTHORS)
        .toList()

private fun extractHighlightUrlAndCitation(tags: List<List<String>>): Pair<String?, String?> {
    val rEntries =
        tags
            .filter { it.firstOrNull() == "r" }
            .map { tag ->
                val marker =
                    tag
                        .getOrNull(2)
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                        .orEmpty()
                marker to tag.getOrNull(1)
            }.filter { it.first != "mention" }
    val urls = rEntries.mapNotNull { (marker, raw) -> sanitizeHighlightSourceUrl(raw)?.let { marker to it } }
    val rCitations =
        rEntries.mapNotNull { (marker, raw) ->
            if (sanitizeHighlightSourceUrl(raw) == null) {
                sanitizeHighlightSourceCitation(raw)?.let { marker to it }
            } else {
                null
            }
        }
    val iCitation =
        tags
            .asSequence()
            .filter { it.firstOrNull() == "i" }
            .mapNotNull { tag -> sanitizeHighlightSourceCitation(tag.getOrNull(1)) }
            .firstOrNull()
    val bestUrl = urls.firstOrNull { it.first == "source" }?.second ?: urls.firstOrNull { it.first.isEmpty() }?.second
    val bestCitation =
        rCitations.firstOrNull { it.first == "source" }?.second
            ?: iCitation
            ?: rCitations.firstOrNull { it.first.isEmpty() }?.second
    return bestUrl to bestCitation
}

private fun sanitizeHighlightSourceCitation(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val lower = trimmed.lowercase(Locale.ROOT)
    val disallowed =
        trimmed.isEmpty() ||
            lower.contains("://") ||
            DISALLOWED_CITATION_SCHEMES.any { lower.startsWith(it) }
    return if (disallowed) null else trimmed.safeField().takeIf(String::isNotBlank)
}

private fun extractHighlightSourceEvent(tags: List<List<String>>): Pair<String, String>? {
    val candidates =
        tags
            .asSequence()
            .mapNotNull { tag -> parseSourceEventCandidate(tag) }
            .toList()
    return candidates.firstOrNull { it.marker == "source" }?.value
        ?: candidates.firstOrNull { it.marker.isEmpty() && it.tagName == "a" }?.value
        ?: candidates.firstOrNull { it.marker.isEmpty() && it.tagName == "e" }?.value
}

private data class SourceEventCandidate(
    val tagName: String,
    val marker: String,
    val value: Pair<String, String>,
)

private fun parseSourceEventCandidate(tag: List<String>): SourceEventCandidate? {
    val name = tag.firstOrNull() ?: return null
    val trailing =
        tag
            .takeIf { it.size > 2 }
            ?.lastOrNull()
            ?.trim()
            ?.lowercase(Locale.ROOT)
    val rawRole =
        tag
            .getOrNull(TAG_ROLE_INDEX)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()
    // NIP-01 allows an `e` tag's fourth element to hold the author's 64-hex pubkey rather than a role marker.
    val marker = if (name == "e" && HEX_64_REGEX.matches(rawRole)) "" else rawRole
    val parsed =
        when {
            trailing == "mention" || marker == "mention" -> null
            name == "a" -> parseHighlightAddressTag(tag.getOrNull(1))
            name == "e" ->
                tag
                    .getOrNull(1)
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf(HEX_64_REGEX::matches)
                    ?.let { hex -> hex to compactEventReference(hex) }
            else -> null
        }
    return parsed?.let { SourceEventCandidate(tagName = name, marker = marker, value = it) }
}

private fun sanitizeHighlightSourceUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    val validShape =
        trimmed.isNotEmpty() &&
            trimmed.length <= MAX_SOURCE_URL_LENGTH &&
            trimmed.none { it.isWhitespace() || it.isISOControl() } &&
            trimmed.startsWith("https://", ignoreCase = true)
    return trimmed.takeIf { validShape && isOpenableMarkdownLink(it) }
}

private fun formatSourceUrlLabel(url: String): String =
    runCatching {
        val uri = URI(url)
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val combined =
            if (host.isNotEmpty() && path.isNotEmpty() && path.length <= MAX_SOURCE_PATH_LENGTH) {
                "$host$path"
            } else {
                host.ifEmpty { url }
            }
        combined.safeField()
    }.getOrElse { url.safeField() }

private fun parseHighlightAddressTag(raw: String?): Pair<String, String>? {
    val trimmed = raw?.trim().orEmpty()
    val match =
        trimmed
            .takeIf { it.length <= MAX_EVENT_REF_LENGTH && it.none(Char::isISOControl) }
            ?.let(ADDRESS_TAG_REGEX::matchEntire)
    val kind = match?.groupValues?.get(1)?.toIntOrNull()
    val pubkey = match?.groupValues?.get(2)?.lowercase(Locale.ROOT)
    val identifier = match?.groupValues?.get(3).orEmpty()
    val replaceable = kind == 0 || kind == 3 || kind in REPLACEABLE_KIND_MIN..REPLACEABLE_KIND_MAX
    val validKind = kind in ADDRESSABLE_KIND_MIN..ADDRESSABLE_KIND_MAX || (identifier.isEmpty() && replaceable)
    return if (validKind && pubkey != null) {
        val canonical = "$kind:$pubkey:$identifier"
        val label = identifier.safeField().takeIf(String::isNotBlank) ?: compactEventReference(canonical)
        canonical to label
    } else {
        null
    }
}
