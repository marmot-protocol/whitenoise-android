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
 * Cache-only event reference extraction for Compose/Main paths. Schedules bounded off-main warms
 * solely for public-event candidate tokens in [doc] (card targets and repeat aliases), then reads
 * resolved occurrences from cache without queueing arbitrary link destinations.
 */
internal fun nostrEventReferencesCachedOrScheduleWarm(doc: MarkdownDocumentFfi): List<NostrEventReferenceOccurrence> {
    collectCandidateEventTokens(doc, includeRepeatWrappers = true).forEach { token ->
        MdkReferenceDecoder.decodeCachedOrScheduleWarm(token, ReferenceContextFfi.PROSE)
    }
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

/** Collects every bounded public-event candidate token in [document] (cards and repeat wrappers) for warming. */
internal fun nostrEventReferenceTokens(document: MarkdownDocumentFfi): Set<String> =
    collectCandidateEventTokens(
        document = document,
        includeRepeatWrappers = true,
    )

/** True when any candidate card-reference token in [document] is not yet decoded in cache. */
internal fun hasUncachedNostrEventReference(document: MarkdownDocumentFfi): Boolean =
    collectCandidateEventTokens(document, includeRepeatWrappers = false).any { token ->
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

/** Walks [document] collecting up to [MAX_CANDIDATE_TOKENS_PER_DOCUMENT] card and optional repeat tokens. */
private fun collectCandidateEventTokens(
    document: MarkdownDocumentFfi,
    includeRepeatWrappers: Boolean,
): Set<String> {
    val tokens = LinkedHashSet<String>()
    CandidateEventTokenWalker(tokens, includeRepeatWrappers).walkBlocks(document.blocks)
    return tokens
}

private class CandidateEventTokenWalker(
    private val out: MutableSet<String>,
    private val includeRepeatWrappers: Boolean,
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
                if (out.size >= MAX_CANDIDATE_TOKENS_PER_DOCUMENT) return@forEach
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

    /** Adds [bech32] when [hrp] names a public event. */
    private fun addEntity(
        hrp: MarkdownNostrHrpFfi,
        bech32: String,
    ) {
        if (hrp.isPublicEventHrp()) out += bech32.trim()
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

    /** Records a bare/nostr:-wrapped public event token (never an HTTP URL), returning true when matched. */
    private fun addNostrRepeatToken(raw: String): Boolean {
        val bare = stripEventNostrScheme(raw)
        if (bare.length > MAX_HTTP_DESTINATION_LENGTH || !bare.startsWithPublicEventHrp()) return false
        out += bare
        return true
    }
}

/** True when [this] starts with a NIP-19 public event HRP (`note1`, `nevent1`, or `naddr1`). */
private fun String.startsWithPublicEventHrp(): Boolean =
    startsWith("note1", ignoreCase = true) ||
        startsWith("nevent1", ignoreCase = true) ||
        startsWith("naddr1", ignoreCase = true)
