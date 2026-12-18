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
private val NIP19_EVENT_SEGMENT =
    Regex("(?i)(?<![$NIP19_BODY_CHARS])(?:note|nevent|naddr)1[$NIP19_BODY_CHARS]+(?![$NIP19_BODY_CHARS])")

/**
 * Schedules bounded off-main warms for public-event candidate tokens in [doc] without queueing
 * arbitrary web link destinations. Card candidates are warmed in their own bounded pass ahead of
 * repeat-wrapper aliases so non-card labeled Nostr links cannot starve card previews.
 */
internal fun scheduleNostrEventReferenceWarms(doc: MarkdownDocumentFfi) {
    val candidates = collectCandidateEventTokens(doc, includeRepeatWrappers = true)
    candidates.cardTokens.forEach { token ->
        MdkReferenceDecoder.decodeCachedOrScheduleWarm(token, ReferenceContextFfi.PROSE)
    }
    candidates.repeatAliasTokens.forEach { token ->
        if (token !in candidates.cardTokens) {
            MdkReferenceDecoder.decodeCachedOrScheduleWarm(token, ReferenceContextFfi.PROSE)
        }
    }
}

/**
 * Cache-only event reference extraction for Compose/Main paths. Schedules bounded off-main warms
 * for card candidates first and repeat aliases second, then reads resolved occurrences from cache
 * without queueing arbitrary link destinations.
 */
internal fun nostrEventReferencesCachedOrScheduleWarm(doc: MarkdownDocumentFfi): List<NostrEventReferenceOccurrence> {
    scheduleNostrEventReferenceWarms(doc)
    return collectNostrEventReferences(doc, NostrEventReferenceDecoder::cachedEventReference)
}

/**
 * Returns a Compose revision token for repeat-hiding memoizations whenever [hiddenEventIds] is
 * non-empty, so cold aliases (`nevent`/`note`/`naddr`) recompute once their off-main decode settles.
 */
internal fun nostrEventRepeatRevision(hiddenEventIds: Set<String>): Int {
    if (hiddenEventIds.isEmpty()) return 0
    return MdkReferenceDecoder.observeProseRevision()
}

/** Collects bounded card candidates first, then bounded repeat-wrapper tokens from [document]. */
internal fun nostrEventReferenceTokens(document: MarkdownDocumentFfi): Set<String> {
    val candidates = collectCandidateEventTokens(document, includeRepeatWrappers = true)
    return LinkedHashSet<String>(candidates.cardTokens.size + candidates.repeatAliasTokens.size).apply {
        addAll(candidates.cardTokens)
        addAll(candidates.repeatAliasTokens)
    }
}

/** True when any candidate card-reference token in [document] is not yet decoded in cache. */
internal fun hasUncachedNostrEventReference(document: MarkdownDocumentFfi): Boolean =
    collectCandidateEventTokens(document, includeRepeatWrappers = false).cardTokens.any { token ->
        MdkReferenceDecoder.decodeCached(token, ReferenceContextFfi.PROSE) == null
    }

/** Pure cache-only [nostrEventStableId] for Compose/Main repeat checks; never schedules decodes. */
internal fun cachedNostrEventStableId(raw: String): String? {
    val bare = stripEventNostrScheme(raw)
    if (!bare.startsWithPublicEventHrp()) return null
    return NostrEventReferenceDecoder.cachedEventReference(bare)?.stableId
}

/** Cache-only [onlyRepeatsRepresentedEvents] for Compose/Main rendering paths. */
internal fun List<MarkdownInlineFfi>.onlyRepeatsRepresentedEventsCached(represented: Set<String>): Boolean =
    onlyRepeatsRepresentedEvents(represented, ::cachedNostrEventStableId)

/** Cache-only [onlyRepeatsRepresentedEvents] for Compose/Main rendering paths. */
internal fun MarkdownDocumentFfi.onlyRepeatsRepresentedEventsCached(represented: Set<String>): Boolean =
    onlyRepeatsRepresentedEvents(represented, ::cachedNostrEventStableId)

/** Cache-only [withoutRepeatsOf] for Compose/Main rendering paths. */
internal fun List<MarkdownInlineFfi>.withoutRepeatsOfCached(represented: Set<String>): List<MarkdownInlineFfi> =
    withoutRepeatsOf(represented, ::cachedNostrEventStableId)

/** Separate bounded candidate pools so repeat aliases never exhaust the card-preview warm budget. */
private data class CandidateEventTokens(
    val cardTokens: Set<String>,
    val repeatAliasTokens: Set<String>,
)

/** Walks [document] collecting separate bounded pools of card candidates and optional repeat aliases. */
private fun collectCandidateEventTokens(
    document: MarkdownDocumentFfi,
    includeRepeatWrappers: Boolean,
): CandidateEventTokens {
    val cardTokens = LinkedHashSet<String>()
    val repeatAliasTokens = LinkedHashSet<String>()
    CandidateEventTokenWalker(cardTokens, repeatAliasTokens, includeRepeatWrappers).walkBlocks(document.blocks)
    return CandidateEventTokens(cardTokens, repeatAliasTokens)
}

private class CandidateEventTokenWalker(
    private val cardTokens: MutableSet<String>,
    private val repeatAliasTokens: MutableSet<String>,
    private val includeRepeatWrappers: Boolean,
) {
    /** True once every requested candidate pool has reached [MAX_CANDIDATE_TOKENS_PER_DOCUMENT]. */
    private val isFull: Boolean
        get() =
            cardTokens.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT &&
                (!includeRepeatWrappers || repeatAliasTokens.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT)

    /** Traverses [blocks] until every active candidate pool is full. */
    fun walkBlocks(blocks: List<MarkdownBlockFfi>) {
        for (block in blocks) {
            if (isFull) break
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
            is MarkdownBlockFfi.ListBlock -> block.items.forEach { if (!isFull) walkBlocks(it.blocks) }
            is MarkdownBlockFfi.Table -> walkTable(block)
            is MarkdownBlockFfi.CodeBlock,
            is MarkdownBlockFfi.MathBlock,
            MarkdownBlockFfi.ThematicBreak,
            -> Unit
        }
    }

    /** Traverses table headers and cells while any active candidate pool has room. */
    private fun walkTable(table: MarkdownBlockFfi.Table) {
        table.header.forEach { if (!isFull) walkInlines(it.inlines) }
        table.rows.forEach { row ->
            row.forEach { if (!isFull) walkInlines(it.inlines) }
        }
    }

    /** Traverses [inlines] until every active candidate pool is full. */
    private fun walkInlines(inlines: List<MarkdownInlineFfi>) {
        for (inline in inlines) {
            if (isFull) break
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
            is MarkdownInlineFfi.Text,
            is MarkdownInlineFfi.Code,
            is MarkdownInlineFfi.Math,
            is MarkdownInlineFfi.Timestamp,
            MarkdownInlineFfi.SoftBreak,
            MarkdownInlineFfi.HardBreak,
            -> Unit
        }
    }

    /** Extracts HTTP card segments, nostr repeat destinations/labels, and child inline tokens from [link]. */
    private fun walkLink(link: MarkdownInlineFfi.Link) {
        link.webDestinationOrNull()?.let(::addHttpTokens)
        if (includeRepeatWrappers && addNostrRepeatToken(link.dest)) {
            link.children.forEach { child ->
                if (repeatAliasTokens.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) return@forEach
                if (child is MarkdownInlineFfi.Text) addNostrRepeatToken(child.content)
            }
        }
        walkInlines(link.children)
    }

    /** Extracts HTTP card segments and nested alt-text tokens from [image]. */
    private fun walkImage(image: MarkdownInlineFfi.Image) {
        image.webDestinationOrNull()?.let(::addHttpTokens)
        walkInlines(image.alt)
    }

    /** Extracts HTTP card segments or nostr repeat URLs from [autolink]. */
    private fun walkAutolink(autolink: MarkdownInlineFfi.Autolink) {
        autolink.webDestinationOrNull()?.let(::addHttpTokens)
        if (includeRepeatWrappers) addNostrRepeatToken(autolink.url)
    }

    /** Adds [bech32] to the card pool when [hrp] names a public event. */
    private fun addEntity(
        hrp: MarkdownNostrHrpFfi,
        bech32: String,
    ) {
        if (hrp.isPublicEventHrp() && cardTokens.size < MAX_CANDIDATE_TOKENS_PER_DOCUMENT) {
            cardTokens += bech32.trim()
        }
    }

    /** Extracts bounded NIP-19 card segments from an HTTP(S) [destination]. */
    private fun addHttpTokens(destination: String) {
        if (cardTokens.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) return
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
            cardTokens += match.value.trim()
            if (cardTokens.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) break
        }
    }

    /** Records a bare/nostr:-wrapped public event alias in the repeat pool, returning true when matched. */
    private fun addNostrRepeatToken(raw: String): Boolean {
        val bare = stripEventNostrScheme(raw)
        val valid =
            repeatAliasTokens.size < MAX_CANDIDATE_TOKENS_PER_DOCUMENT &&
                bare.length <= MAX_HTTP_DESTINATION_LENGTH &&
                bare.startsWithPublicEventHrp()
        if (valid) repeatAliasTokens += bare
        return valid
    }
}

/** True when [this] starts with a NIP-19 public event HRP (`note1`, `nevent1`, or `naddr1`). */
private fun String.startsWithPublicEventHrp(): Boolean =
    startsWith("note1", ignoreCase = true) ||
        startsWith("nevent1", ignoreCase = true) ||
        startsWith("naddr1", ignoreCase = true)
