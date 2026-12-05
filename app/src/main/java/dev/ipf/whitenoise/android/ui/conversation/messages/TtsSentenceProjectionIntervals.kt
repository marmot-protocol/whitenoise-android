package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.audio.tts.TtsChunk
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection

/** Half-open offsets into the projected speech text for a sentence or reused fragment. */
internal data class SentenceSourceInterval(
    val start: Int,
    val end: Int,
)

/** Covers every chunk of a sentence when no prepared provenance exists. */
private fun sentenceSourceInterval(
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

/** Maps prepared sentence source ranges back into the projected speech coordinate space. */
internal fun projectionSentenceChunks(
    projection: SpeakableTextProjection,
    prepared: PreparedSpeechMessage,
): List<TtsChunk> =
    prepared.sentences.flatMap { sentence ->
        sentence.utterance.originRuns.flatMap { it.sources }.distinct().flatMap { source ->
            projection.spans.mapNotNull { span ->
                if (span.leafId != source.leafId) return@mapNotNull null
                val start = maxOf(source.start, span.visibleStart)
                val end = minOf(source.end, span.visibleEnd)
                if (start >= end) return@mapNotNull null
                TtsChunk(
                    "",
                    sentence.ordinal,
                    sentenceIndex = sentence.ordinal,
                    sourceStart = span.spokenStart + start - span.visibleStart,
                    sourceEnd = span.spokenStart + end - span.visibleStart,
                )
            }
        }
    }

/** Keep reused headers and their row separate from every intervening row. */
internal fun sentenceProjectionIntervals(
    ordinal: Int,
    chunks: List<TtsChunk>,
    projection: SpeakableTextProjection,
    prepared: dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage?,
): List<SentenceSourceInterval> {
    if (prepared == null) return listOfNotNull(sentenceSourceInterval(ordinal, chunks))
    return prepared.sentences
        .firstOrNull { it.ordinal == ordinal }
        ?.let { sentence ->
            preparedProjectionIntervals(ordinal, chunks, projection, sentence)
        }.orEmpty()
}

/** Preserves gaps between disjoint source leaves while including their adjacent spoken whitespace. */
private fun preparedProjectionIntervals(
    ordinal: Int,
    chunks: List<TtsChunk>,
    projection: SpeakableTextProjection,
    sentence: dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence,
): List<SentenceSourceInterval> {
    val sources =
        sentence.utterance.originRuns
            .flatMap { it.sources }
            .groupBy { it.leafId }
    val sentenceChunks = chunks.filter { it.sentenceIndex == ordinal }
    val firstSpoken = sentenceChunks.minOfOrNull { it.sourceStart } ?: return emptyList()
    val lastSpoken = sentenceChunks.maxOf { it.sourceEnd }
    val intervals =
        projection.spans
            .mapNotNull { span ->
                val leaf = sources[span.leafId] ?: return@mapNotNull null
                val start = maxOf(span.visibleStart, leaf.minOf { it.start })
                val end = minOf(span.visibleEnd, leaf.maxOf { it.end })
                if (start >= end) {
                    null
                } else {
                    var spokenStart = span.spokenStart + start - span.visibleStart
                    var spokenEnd = span.spokenStart + end - span.visibleStart
                    while (spokenStart > maxOf(span.spokenStart, firstSpoken) &&
                        projection.text[spokenStart - 1].isWhitespace()
                    ) {
                        spokenStart--
                    }
                    while (spokenEnd < minOf(span.spokenEnd, lastSpoken) &&
                        projection.text[spokenEnd].isWhitespace()
                    ) {
                        spokenEnd++
                    }
                    SentenceSourceInterval(spokenStart, spokenEnd)
                }
            }.sortedBy { it.start }
    val merged = mutableListOf<SentenceSourceInterval>()
    for (interval in intervals) {
        val last = merged.lastOrNull()
        if (last != null &&
            interval.start <= last.end
        ) {
            merged[merged.lastIndex] = last.copy(end = maxOf(last.end, interval.end))
        } else {
            merged +=
                interval
        }
    }
    return merged
}
