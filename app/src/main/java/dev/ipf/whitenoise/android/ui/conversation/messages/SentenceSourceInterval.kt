package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.audio.tts.TtsChunk
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceSpan
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan
import kotlin.math.max
import kotlin.math.min

private val TABLE_HEADER_LEAF_PATTERN = Regex("/h\\d+(?:/|$)")
private val TABLE_BODY_LEAF_PATTERN = Regex("/r\\d+/c\\d+(?:/|$)")

internal data class RenderedProjectionSpan(
    val source: SpeakableTextProjectionSpan,
    val renderedStart: Int,
)

internal data class RenderedInterval(
    val start: Int,
    val end: Int,
)

internal data class SentenceSourceInterval(
    val start: Int,
    val end: Int,
)

/** Computes the legacy chunk-based spoken interval for [sentenceIndex] when no prepared speech is attached. */
internal fun sentenceSourceInterval(
    sentenceIndex: Int,
    sentenceChunks: List<TtsChunk>,
): SentenceSourceInterval? {
    val chunks = sentenceChunks.filter { it.sentenceIndex == sentenceIndex }
    if (chunks.isEmpty()) return null
    return SentenceSourceInterval(
        start = chunks.minOf(TtsChunk::sourceStart),
        end = chunks.maxOf(TtsChunk::sourceEnd),
    )
}

/** Keep reused headers and their row separate from every intervening row. */
internal fun sentenceProjectionIntervals(
    ordinal: Int,
    chunks: List<TtsChunk>,
    projection: SpeakableTextProjection,
    prepared: PreparedSpeechMessage?,
): List<SentenceSourceInterval> {
    if (prepared == null) return listOfNotNull(sentenceSourceInterval(ordinal, chunks))
    val spansByLeafId = projection.spans.groupBy(SpeakableTextProjectionSpan::leafId)
    return prepared.sentences
        .firstOrNull { it.ordinal == ordinal }
        ?.let { sentence ->
            preparedProjectionIntervals(spansByLeafId, projection, sentence)
        }.orEmpty()
}

/**
 * Projects a prepared sentence back to spoken intervals in [projection] using the per-leaf source
 * hull so connectors inside one leaf (such as diagram arrows) stay highlighted as one band.
 * When [excludeRepeatedTableHeaders] is true and the sentence contains both table header and body
 * row leaves, repeated header leaves are excluded so follow-along bounds track the active body row.
 */
internal fun preparedProjectionIntervals(
    spansByLeafId: Map<String, List<SpeakableTextProjectionSpan>>,
    projection: SpeakableTextProjection,
    sentence: PreparedSentence,
    excludeRepeatedTableHeaders: Boolean = false,
): List<SentenceSourceInterval> {
    val rawSourcesByLeaf =
        sentence.utterance.originRuns
            .flatMap { it.sources }
            .groupBy { it.leafId }
    val sourcesByLeaf =
        if (excludeRepeatedTableHeaders) {
            excludeRepeatedTableHeaderLeaves(rawSourcesByLeaf)
        } else {
            rawSourcesByLeaf
        }
    var firstSpoken = Int.MAX_VALUE
    var lastSpoken = Int.MIN_VALUE
    val rawSpans = ArrayList<Triple<SpeakableTextProjectionSpan, Int, Int>>()
    for ((leafId, leafSources) in sourcesByLeaf) {
        val minSource = leafSources.minOf { it.start }
        val maxSource = leafSources.maxOf { it.end }
        for (span in spansByLeafId[leafId].orEmpty()) {
            val start = maxOf(span.visibleStart, minSource)
            val end = minOf(span.visibleEnd, maxSource)
            val inBounds = span.spokenStart >= 0 && span.spokenEnd <= projection.text.length
            val alignedLength = span.visibleEnd - span.visibleStart == span.spokenEnd - span.spokenStart
            if (start < end && inBounds && alignedLength) {
                val spokenStart = span.spokenStart + start - span.visibleStart
                val spokenEnd = span.spokenStart + end - span.visibleStart
                if (spokenStart < firstSpoken) firstSpoken = spokenStart
                if (spokenEnd > lastSpoken) lastSpoken = spokenEnd
                rawSpans += Triple(span, spokenStart, spokenEnd)
            }
        }
    }
    if (rawSpans.isEmpty()) return emptyList()
    val intervals =
        rawSpans
            .map { (span, rawStart, rawEnd) ->
                expandSentenceIntervalWhitespace(projection.text, span, rawStart, rawEnd, firstSpoken, lastSpoken)
            }.sortedBy { it.start }
    return mergeSentenceIntervals(intervals)
}

private typealias LeafSourceSpans = Map<String, List<SpeechSourceSpan>>

/** Drops repeated table-header leaves when a sentence also references table body-row cells. */
private fun excludeRepeatedTableHeaderLeaves(sourcesByLeaf: LeafSourceSpans): LeafSourceSpans {
    val hasBodyLeaf = sourcesByLeaf.keys.any { TABLE_BODY_LEAF_PATTERN.containsMatchIn(it) }
    val hasHeaderLeaf = hasBodyLeaf && sourcesByLeaf.keys.any { TABLE_HEADER_LEAF_PATTERN.containsMatchIn(it) }
    return if (hasHeaderLeaf) {
        sourcesByLeaf.filterKeys { !TABLE_HEADER_LEAF_PATTERN.containsMatchIn(it) }
    } else {
        sourcesByLeaf
    }
}

/** Expands a raw spoken interval across adjacent in-sentence whitespace inside [span]. */
@Suppress("LongParameterList")
private fun expandSentenceIntervalWhitespace(
    text: String,
    span: SpeakableTextProjectionSpan,
    rawStart: Int,
    rawEnd: Int,
    firstSpoken: Int,
    lastSpoken: Int,
): SentenceSourceInterval {
    var spokenStart = rawStart
    var spokenEnd = rawEnd
    val minStart = maxOf(span.spokenStart, firstSpoken)
    while (spokenStart > minStart && text[spokenStart - 1].isWhitespace()) {
        spokenStart--
    }
    val maxEnd = minOf(span.spokenEnd, lastSpoken)
    while (spokenEnd < maxEnd && text[spokenEnd].isWhitespace()) {
        spokenEnd++
    }
    return SentenceSourceInterval(spokenStart, spokenEnd)
}

/** Merges sorted overlapping or adjacent spoken intervals into disjoint half-open spans. */
private fun mergeSentenceIntervals(intervals: List<SentenceSourceInterval>): List<SentenceSourceInterval> {
    val merged = ArrayList<SentenceSourceInterval>(intervals.size)
    for (interval in intervals) {
        val last = merged.lastOrNull()
        if (last != null && interval.start <= last.end) {
            merged[merged.lastIndex] = last.copy(end = maxOf(last.end, interval.end))
        } else {
            merged += interval
        }
    }
    return merged
}

/** Maps a spoken word's visible spans into rendered offsets, falling back to verbatim or primary spans. */
internal fun visibleWordHighlight(
    visibleWord: List<TtsVisibleTextSpan>,
    renderedLeafId: String,
    renderedText: String,
    projection: SpeakableTextProjection,
    mappedSpans: List<RenderedProjectionSpan>,
): IntRange? {
    val intervals = ArrayList<RenderedInterval>()
    val verbatimLeaf = projection.visibleLeaves[renderedLeafId] == renderedText
    for (visibleSpan in visibleWord) {
        val mapped =
            mapVisibleWordSpan(visibleSpan, renderedLeafId, renderedText.length, verbatimLeaf, mappedSpans)
                ?: return null
        intervals += mapped
    }
    return contiguousRange(intervals)
        ?: intervals.firstOrNull()?.takeIf { it.start >= 0 && it.start < it.end }?.let { it.start until it.end }
}

/** Projects one visible word span through [mappedSpans], or directly for verbatim code/math leaves. */
@Suppress("ReturnCount")
private fun mapVisibleWordSpan(
    visibleSpan: TtsVisibleTextSpan,
    renderedLeafId: String,
    renderedTextLength: Int,
    verbatimLeaf: Boolean,
    mappedSpans: List<RenderedProjectionSpan>,
): List<RenderedInterval>? {
    if (!visibleSpan.leafId.belongsToRenderedLeaf(renderedLeafId) || visibleSpan.start >= visibleSpan.end) {
        return null
    }
    var visibleCursor = visibleSpan.start
    val spanIntervals = ArrayList<RenderedInterval>()
    val pieces =
        mappedSpans.filter { mapped ->
            mapped.source.leafId == visibleSpan.leafId &&
                mapped.source.visibleEnd > visibleSpan.start &&
                mapped.source.visibleStart < visibleSpan.end
        }
    for (mapped in pieces) {
        val overlapStart = max(visibleSpan.start, mapped.source.visibleStart)
        val overlapEnd = min(visibleSpan.end, mapped.source.visibleEnd)
        if (overlapStart != visibleCursor) {
            visibleCursor = -1
            break
        }
        spanIntervals +=
            RenderedInterval(
                start = mapped.renderedStart + overlapStart - mapped.source.visibleStart,
                end = mapped.renderedStart + overlapEnd - mapped.source.visibleStart,
            )
        visibleCursor = overlapEnd
    }
    if (visibleCursor == visibleSpan.end) return spanIntervals
    val inBounds = visibleSpan.start in 0 until visibleSpan.end && visibleSpan.end <= renderedTextLength
    return if (verbatimLeaf && visibleSpan.leafId == renderedLeafId && inBounds) {
        listOf(RenderedInterval(visibleSpan.start, visibleSpan.end))
    } else {
        null
    }
}

/** Combines strictly adjacent positive-width rendered intervals into one contiguous range, or null if disjoint. */
internal fun contiguousRange(intervals: List<RenderedInterval>): IntRange? {
    val ordered = intervals.sortedBy(RenderedInterval::start)
    val first = ordered.firstOrNull() ?: return null
    var valid = first.start >= 0 && first.start < first.end
    var end = first.end
    for (interval in ordered.drop(1)) {
        if (interval.start != end || interval.start >= interval.end) {
            valid = false
            break
        }
        end = interval.end
    }
    return if (valid) first.start until end else null
}

/** True when this leaf ID equals [renderedLeafId] or is a nested child path under it. */
internal fun String.belongsToRenderedLeaf(renderedLeafId: String): Boolean {
    val prefix = "$renderedLeafId/"
    return this == renderedLeafId || startsWith(prefix)
}
