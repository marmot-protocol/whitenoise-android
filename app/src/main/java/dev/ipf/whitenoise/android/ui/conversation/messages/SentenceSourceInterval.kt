package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.audio.tts.TtsChunk
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan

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
 */
internal fun preparedProjectionIntervals(
    spansByLeafId: Map<String, List<SpeakableTextProjectionSpan>>,
    projection: SpeakableTextProjection,
    sentence: PreparedSentence,
): List<SentenceSourceInterval> {
    val sourcesByLeaf =
        sentence.utterance.originRuns
            .flatMap { it.sources }
            .groupBy { it.leafId }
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
