package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import java.net.URI

private const val MAX_CANDIDATE_TOKENS_PER_DOCUMENT = 16
private const val MAX_HTTP_DESTINATION_LENGTH = 8_192
private const val NIP19_BODY_CHARS = "ac-hj-np-z02-9"
private val EVENT_ENTITY_PREFIX = Regex("(?i)(?:note|nevent|naddr)1")
private val NIP19_EVENT_SEGMENT =
    Regex("(?i)(?<![$NIP19_BODY_CHARS])(?:note|nevent|naddr)1[$NIP19_BODY_CHARS]+(?![$NIP19_BODY_CHARS])")

/**
 * Cache-only event reference extraction for Compose/Main paths. Observes narrow revision buckets
 * and schedules bounded off-main warms for every uncached event and repeat token in [doc].
 */
internal fun nostrEventReferencesCachedOrScheduleWarm(doc: MarkdownDocumentFfi): List<NostrEventReferenceOccurrence> {
    val references =
        collectNostrEventReferences(doc, NostrEventReferenceDecoder::cachedEventReferenceOrScheduleWarm)
    val repeatTokens = collectCandidateEventTokens(doc, cardsOnly = false)
    repeatTokens.forEach { token ->
        MdkReferenceDecoder.decodeCachedOrScheduleWarm(token, ReferenceContextFfi.PROSE)
    }
    return references
}

/**
 * Returns a Compose revision token for repeat-hiding memoizations whenever [hiddenEventIds] is
 * non-empty, so cold aliases (`nevent`/`note`/`naddr`) recompute once their off-main decode settles.
 */
internal fun nostrEventRepeatRevision(hiddenEventIds: Set<String>): Int {
    if (hiddenEventIds.isEmpty()) return 0
    return MdkReferenceDecoder.observeProseRevision()
}

/** Collects every raw event-reference token in [document] (cards and repeat wrappers) for off-main warming. */
internal fun nostrEventReferenceTokens(document: MarkdownDocumentFfi): Set<String> =
    collectCandidateEventTokens(document, cardsOnly = false) + collectCandidateEventTokens(document, cardsOnly = true)

/** True when any candidate card-reference token in [document] is not yet decoded in cache. */
internal fun hasUncachedNostrEventReference(document: MarkdownDocumentFfi): Boolean =
    collectCandidateEventTokens(document, cardsOnly = true).any { token ->
        MdkReferenceDecoder.decodeCached(token, ReferenceContextFfi.PROSE) == null
    }

/** Cache-only [nostrEventStableId] for Compose/Main paths; schedules an off-main warm on miss. */
internal fun cachedNostrEventStableId(raw: String): String? =
    NostrEventReferenceDecoder
        .cachedEventReferenceOrScheduleWarm(stripEventNostrScheme(raw))
        ?.stableId

/** Cache-only [onlyRepeatsRepresentedEvents] for Compose/Main rendering paths. */
internal fun List<MarkdownInlineFfi>.onlyRepeatsRepresentedEventsCached(represented: Set<String>): Boolean =
    onlyRepeatsRepresentedEvents(represented, ::cachedNostrEventStableId)

/** Cache-only [onlyRepeatsRepresentedEvents] for Compose/Main rendering paths. */
internal fun MarkdownDocumentFfi.onlyRepeatsRepresentedEventsCached(represented: Set<String>): Boolean =
    onlyRepeatsRepresentedEvents(represented, ::cachedNostrEventStableId)

/** Cache-only [withoutRepeatsOf] for Compose/Main rendering paths. */
internal fun List<MarkdownInlineFfi>.withoutRepeatsOfCached(represented: Set<String>): List<MarkdownInlineFfi> =
    withoutRepeatsOf(represented, ::cachedNostrEventStableId)

/** Walks [document] collecting up to [MAX_CANDIDATE_TOKENS_PER_DOCUMENT] card or repeat tokens. */
private fun collectCandidateEventTokens(
    document: MarkdownDocumentFfi,
    cardsOnly: Boolean,
): Set<String> {
    val tokens = LinkedHashSet<String>()
    CandidateEventTokenWalker(tokens, cardsOnly).walkBlocks(document.blocks)
    return tokens
}

private class CandidateEventTokenWalker(
    private val out: MutableSet<String>,
    private val cardsOnly: Boolean,
) {
    /** Traverses [blocks] until the per-document candidate cap is reached. */
    fun walkBlocks(blocks: List<MarkdownBlockFfi>) {
        for (block in blocks) {
            if (out.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) break
            walkBlock(block)
        }
    }

    /** Dispatches one prose container block while skipping code and math literals. */
    private fun walkBlock(block: MarkdownBlockFfi) {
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

    /** Traverses [inlines] until the per-document candidate cap is reached. */
    private fun walkInlines(inlines: List<MarkdownInlineFfi>) {
        for (inline in inlines) {
            if (out.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) break
            walkInline(inline)
        }
    }

    /** Collects candidate event or repeat tokens from one inline node. */
    private fun walkInline(inline: MarkdownInlineFfi) {
        when (inline) {
            is MarkdownInlineFfi.NostrMention -> addEntity(inline.entity.hrp, inline.entity.bech32)
            is MarkdownInlineFfi.NostrUri -> addEntity(inline.entity.hrp, inline.entity.bech32)
            is MarkdownInlineFfi.Link -> walkLink(inline)
            is MarkdownInlineFfi.Image -> walkImage(inline)
            is MarkdownInlineFfi.Autolink -> walkAutolink(inline)
            is MarkdownInlineFfi.Emph -> walkInlines(inline.children)
            is MarkdownInlineFfi.Strong -> walkInlines(inline.children)
            is MarkdownInlineFfi.Strikethrough -> walkInlines(inline.children)
            is MarkdownInlineFfi.Text -> if (!cardsOnly) addNostrRepeatToken(inline.content)
            is MarkdownInlineFfi.Code,
            is MarkdownInlineFfi.Math,
            is MarkdownInlineFfi.Timestamp,
            MarkdownInlineFfi.SoftBreak,
            MarkdownInlineFfi.HardBreak,
            -> Unit
        }
    }

    /** Extracts HTTP card segments, nostr repeat destinations, and child inline tokens from [link]. */
    private fun walkLink(link: MarkdownInlineFfi.Link) {
        if (cardsOnly) link.webDestinationOrNull()?.let(::addHttpTokens)
        if (!cardsOnly) addNostrRepeatToken(link.dest)
        walkInlines(link.children)
    }

    /** Extracts HTTP card segments and nested alt-text tokens from [image]. */
    private fun walkImage(image: MarkdownInlineFfi.Image) {
        if (cardsOnly) image.webDestinationOrNull()?.let(::addHttpTokens)
        walkInlines(image.alt)
    }

    /** Extracts HTTP card segments or nostr repeat URLs from [autolink]. */
    private fun walkAutolink(autolink: MarkdownInlineFfi.Autolink) {
        if (cardsOnly) autolink.webDestinationOrNull()?.let(::addHttpTokens)
        if (!cardsOnly) addNostrRepeatToken(autolink.url)
    }

    /** Adds [bech32] when collecting card targets and [hrp] names a public event. */
    private fun addEntity(
        hrp: MarkdownNostrHrpFfi,
        bech32: String,
    ) {
        if (cardsOnly && hrp.isPublicEventHrp()) out += bech32.trim()
    }

    /** Extracts bounded NIP-19 event segments from an HTTP(S) [destination]. */
    private fun addHttpTokens(destination: String) {
        val uri =
            destination
                .takeIf { it.length <= MAX_HTTP_DESTINATION_LENGTH }
                ?.let { runCatching { URI(it.trim()) }.getOrNull() }
                ?.takeIf {
                    it.scheme?.equals("https", ignoreCase = true) == true ||
                        it.scheme?.equals("http", ignoreCase = true) == true
                } ?: return
        val searchable = listOfNotNull(uri.rawPath, uri.rawQuery, uri.rawFragment).joinToString("&")
        for (match in NIP19_EVENT_SEGMENT.findAll(searchable)) {
            out += match.value.trim()
            if (out.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) break
        }
    }

    /** Records a bare repeat-candidate token when [raw] begins with a public event prefix. */
    private fun addNostrRepeatToken(raw: String) {
        val bare = stripEventNostrScheme(raw)
        if (EVENT_ENTITY_PREFIX.containsMatchIn(bare) && bare.length <= MAX_HTTP_DESTINATION_LENGTH) {
            out += bare
        }
    }
}
