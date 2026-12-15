package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import java.net.URI

/**
 * Extract public-event pointers from the typed Markdown document. Message text
 * is never rescanned: only parser-recognized Nostr entities and HTTP(S) link
 * destinations are considered.
 */
internal data class NostrEventReferenceOccurrence(
    val reference: NostrEventReference,
    val authoredReference: String,
)

@Suppress("MaxLineLength")
internal fun nostrEventReferences(document: MarkdownDocumentFfi): List<NostrEventReferenceOccurrence> = NostrEventReferenceCollector().collect(document)

/**
 * Cheap admission to the parser and event-card cache for bare public event tokens, explicit Nostr URIs and
 * HTTP(S) link destinations. The pinned MarmotKit parser recognizes bare identifiers at word boundaries and
 * validates their checksum before emitting a typed NostrUri. The collector still validates the decoded payload.
 * A shape match here may be rejected by the parser, for example inside code or when its checksum is invalid.
 */
internal fun mayNameNostrEventCardReference(text: String): Boolean =
    EVENT_ENTITY_PREFIX.containsMatchIn(text) &&
        (
            NOSTR_EVENT_URI.containsMatchIn(text) ||
                BARE_NOSTR_EVENT.containsMatchIn(text) ||
                text.withoutMarkdownEscapes().containsHttpEventLink()
        )

/**
 * Whether an unbroken run of non-whitespace carries an HTTP(S) scheme and, after it, the NIP-19 event segment
 * [NostrEventReferenceCollector] reads a card from. Each matcher only moves forward through the text, so the work stays
 * linear: a repeated scheme never rescans the rest of its run, and no matcher is reset or given a region, which on
 * Android copies the whole input again.
 */
private fun String.containsHttpEventLink(): Boolean {
    val scheme = HTTP_SCHEME.toPattern().matcher(this)
    val segment = NIP19_EVENT_SEGMENT.toPattern().matcher(this)
    val whitespace = WHITESPACE.toPattern().matcher(this)
    var hasSegment = segment.find()
    var hasWhitespace = whitespace.find()
    var runEnd = -1
    while (hasSegment && scheme.find()) {
        // A later scheme in the run already searched from an earlier one can only find less.
        if (scheme.start() < runEnd) continue
        while (hasWhitespace && whitespace.start() < scheme.end()) hasWhitespace = whitespace.find()
        runEnd = if (hasWhitespace) whitespace.start() else length
        while (hasSegment && segment.start() < scheme.end()) hasSegment = segment.find()
        if (hasSegment && segment.start() < runEnd) return true
    }
    return false
}

/**
 * [this] with every backslash that escapes an ASCII punctuation character removed, as CommonMark, and MDK's
 * `parse_link_destination`, unescape a link destination. A `nostr:` URI is not unescaped: MDK reads it from the raw
 * text, where an escaped colon is literal. Returns [this] when it has no backslash.
 */
private fun String.withoutMarkdownEscapes(): String {
    if ('\\' !in this) return this
    return buildString(length) {
        var index = 0
        while (index < this@withoutMarkdownEscapes.length) {
            val char = this@withoutMarkdownEscapes[index]
            val next = this@withoutMarkdownEscapes.getOrNull(index + 1)
            if (char == '\\' && next != null && next in ASCII_PUNCTUATION) {
                append(next)
                index += 2
            } else {
                append(char)
                index += 1
            }
        }
    }
}

/** CommonMark's escapable characters: every ASCII punctuation character. */
private const val ASCII_PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

/**
 * True only when every non-whitespace token in the authored message is one of
 * the event pointers represented by a card. Embedded references remain in the
 * Markdown body so hiding the duplicate preview never removes surrounding
 * prose or a meaningful link label.
 */
internal fun messageContainsOnlyNostrEventReferences(
    message: String,
    references: List<NostrEventReferenceOccurrence>,
): Boolean {
    if (references.isEmpty()) return false
    val authored = references.mapTo(HashSet()) { it.authoredReference.normalizedNostrReference() }
    val tokens = message.trim().split(WHITESPACE).filter(String::isNotBlank)
    return tokens.isNotEmpty() && tokens.all { it.normalizedNostrReference() in authored }
}

private fun String.normalizedNostrReference(): String {
    val trimmed = trim()
    return trimmed.removePrefixIgnoringCase("nostr:").lowercase()
}

private fun String.removePrefixIgnoringCase(prefix: String): String =
    if (startsWith(prefix, ignoreCase = true)) {
        substring(prefix.length)
    } else {
        this
    }

private class NostrEventReferenceCollector {
    val references = LinkedHashMap<String, NostrEventReferenceOccurrence>()

    fun collect(document: MarkdownDocumentFfi): List<NostrEventReferenceOccurrence> {
        walkBlocks(document.blocks)
        return references.values.toList()
    }

    private fun add(raw: String) {
        if (references.size >= MAX_EVENT_REFERENCES_PER_MESSAGE) return
        NostrEventReferenceDecoder.eventReference(raw)?.let { reference ->
            references.putIfAbsent(
                reference.stableId,
                NostrEventReferenceOccurrence(reference, raw.trim()),
            )
        }
    }

    private fun addFromHttpDestination(destination: String) {
        val uri =
            destination
                .takeIf { it.length <= MAX_MARKDOWN_DESTINATION_LENGTH }
                ?.let { runCatching { URI(it.trim()) }.getOrNull() }
                ?.takeIf { it.isHttp() }
        if (uri != null) {
            addReferencesFrom(uri)
        }
    }

    private fun addReferencesFrom(uri: URI) {
        val searchable = listOfNotNull(uri.rawPath, uri.rawQuery, uri.rawFragment).joinToString("&")
        for (match in NIP19_EVENT_SEGMENT.findAll(searchable)) {
            add(match.value)
            if (references.size >= MAX_EVENT_REFERENCES_PER_MESSAGE) break
        }
    }

    private fun walkInlines(inlines: List<MarkdownInlineFfi>) {
        for (inline in inlines) {
            if (references.size >= MAX_EVENT_REFERENCES_PER_MESSAGE) break
            walkInline(inline)
        }
    }

    /** Collects event references from destinations and nested labels while ignoring literal leaves. */
    private fun walkInline(inline: MarkdownInlineFfi) {
        when (inline) {
            is MarkdownInlineFfi.NostrMention ->
                if (inline.entity.hrp.isPublicEventHrp()) add(inline.entity.bech32)
            is MarkdownInlineFfi.NostrUri ->
                if (inline.entity.hrp.isPublicEventHrp()) add(inline.entity.bech32)
            // Only destinations MDK labels `Web` may start an event lookup.
            is MarkdownInlineFfi.Link -> {
                inline.webDestinationOrNull()?.let(::addFromHttpDestination)
                walkInlines(inline.children)
            }
            is MarkdownInlineFfi.Image -> {
                inline.webDestinationOrNull()?.let(::addFromHttpDestination)
                walkInlines(inline.alt)
            }
            is MarkdownInlineFfi.Autolink -> inline.webDestinationOrNull()?.let(::addFromHttpDestination)
            is MarkdownInlineFfi.Emph -> walkInlines(inline.children)
            is MarkdownInlineFfi.Strong -> walkInlines(inline.children)
            is MarkdownInlineFfi.Strikethrough -> walkInlines(inline.children)
            is MarkdownInlineFfi.Text,
            is MarkdownInlineFfi.Code,
            is MarkdownInlineFfi.Math,
            is MarkdownInlineFfi.Timestamp,
            MarkdownInlineFfi.SoftBreak,
            MarkdownInlineFfi.HardBreak,
            -> Unit
        }
    }

    /** Finds event references in every prose container, including disclosure summaries and bodies. */
    private fun walkBlocks(blocks: List<MarkdownBlockFfi>) {
        for (block in blocks) {
            if (references.size >= MAX_EVENT_REFERENCES_PER_MESSAGE) break
            when (block) {
                is MarkdownBlockFfi.Paragraph -> walkInlines(block.inlines)
                is MarkdownBlockFfi.Heading -> walkInlines(block.inlines)
                is MarkdownBlockFfi.BlockQuote -> walkBlocks(block.blocks)
                is MarkdownBlockFfi.Details -> {
                    walkInlines(block.summary)
                    walkBlocks(block.body)
                }
                is MarkdownBlockFfi.ListBlock -> block.items.forEach { walkBlocks(it.blocks) }
                is MarkdownBlockFfi.Table -> {
                    block.header.forEach { walkInlines(it.inlines) }
                    block.rows.flatten().forEach { walkInlines(it.inlines) }
                }
                is MarkdownBlockFfi.CodeBlock,
                is MarkdownBlockFfi.MathBlock,
                MarkdownBlockFfi.ThematicBreak,
                -> Unit
            }
        }
    }
}

private fun URI.isHttp(): Boolean =
    scheme?.equals("https", ignoreCase = true) == true ||
        scheme?.equals("http", ignoreCase = true) == true

/** Whether [this] names a public event: a note, nevent or naddr. */
internal fun MarkdownNostrHrpFfi.isPublicEventHrp(): Boolean =
    this == MarkdownNostrHrpFfi.NOTE || this == MarkdownNostrHrpFfi.NEVENT || this == MarkdownNostrHrpFfi.NADDR

private const val MAX_MARKDOWN_DESTINATION_LENGTH = 8_192
private const val MAX_EVENT_REFERENCES_PER_MESSAGE = 3
private val WHITESPACE = Regex("\\s+")
private const val NIP19_BODY_CHARS = "ac-hj-np-z02-9"
private const val NIP19_EVENT_HRP = "(?:note|nevent|naddr)1"
private val EVENT_ENTITY_PREFIX = Regex("(?i)$NIP19_EVENT_HRP")

/** MDK's `nostr:` URI shape: lowercase, at least six data characters, not fused to a word, digit, `_` or `/`. */
private val NOSTR_EVENT_URI =
    Regex("(?<![A-Za-z0-9_/])nostr:$NIP19_EVENT_HRP[$NIP19_BODY_CHARS]{6,}(?![A-Za-z0-9_/])")

/** MarmotKit 0.17 recognizes bare events only within its 1024-byte token bound. */
private val BARE_NOSTR_EVENT =
    Regex(
        "(?<![A-Za-z0-9_/@])(?<!nostr:)" +
            "(?:note1[$NIP19_BODY_CHARS]{6,1019}|" +
            "nevent1[$NIP19_BODY_CHARS]{6,1017}|naddr1[$NIP19_BODY_CHARS]{6,1018})" +
            "(?![A-Za-z0-9_/])",
    )

private val HTTP_SCHEME = Regex("(?i)https?://")
private val NIP19_EVENT_SEGMENT =
    Regex(
        "(?i)(?<![$NIP19_BODY_CHARS])(?:note|nevent|naddr)1" +
            "[$NIP19_BODY_CHARS]+(?![$NIP19_BODY_CHARS])",
    )

/** Source attachment identity used only to materialize fresh destination media. */
@Immutable
internal data class ForwardAttachmentSource(
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
)

/** Complete user-authored content for one committed message, in source timeline order. */
@Immutable
internal sealed interface ForwardMessagePayload {
    val sourceGroupIdHex: String
    val sourceMessageIdHex: String

    @Immutable
    data class Text(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val text: String,
    ) : ForwardMessagePayload

    @Immutable
    data class Media(
        override val sourceGroupIdHex: String,
        override val sourceMessageIdHex: String,
        val caption: String?,
        val attachments: List<ForwardAttachmentSource>,
        val expiresAtSeconds: ULong? = null,
    ) : ForwardMessagePayload
}

internal enum class ForwardBlockedReason {
    Unsupported,
    PendingAttachment,
    FailedAttachment,
    MalformedAttachment,
    ExpiredAttachment,
    UnavailableAttachment,
    RestrictedAttachment,

    /** The text or caption is longer than other clients show in full. */
    TooLong,
}

internal sealed interface ForwardEligibility {
    data class Eligible(
        val payload: ForwardMessagePayload,
    ) : ForwardEligibility

    data class Blocked(
        val reason: ForwardBlockedReason,
    ) : ForwardEligibility
}

/** A host-era attachment whose source has no remote locator can only be forwarded from local bytes. */
internal fun forwardMediaNeedsLocalBytes(reference: MediaAttachmentReferenceFfi): Boolean {
    val hasSourceEpoch = reference.sourceEpoch != 0uL
    return hasSourceEpoch && reference.locators.isEmpty()
}
