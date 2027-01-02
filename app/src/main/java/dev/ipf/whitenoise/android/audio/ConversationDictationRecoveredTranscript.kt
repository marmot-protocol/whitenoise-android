package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationGapAlignment.RecoveredOverlap
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionCoordinator.Span

/** Merges words kept from a released gap or recovered on Retry, if the request has either. */
internal fun ConversationDictationSecondHearing.Request.mergeRecoveredReadings(
    alignment: ConversationDictationGapAlignment?,
    pieces: List<Span>,
): String? =
    mergeReleasedGap(alignment, pieces)
        ?: if (recoveredSteadySpanIds.isNotEmpty()) mergeRecoveredSteadyPieces(pieces) else null

/** Keeps the original gap words unless the recovered span is confirmed to cover them. */
private fun ConversationDictationSecondHearing.Request.mergeReleasedGap(
    alignment: ConversationDictationGapAlignment?,
    pieces: List<Span>,
): String? {
    val gap = releasedGap ?: return null
    val overlap = alignment?.let { gap.recoveredOverlap(firstTranscript, it, pieces) }
    val allSteadyOverlapsConfirmed = recoveredSteadySpanIds.all { overlap != null && it == gap.recoveredSpanId }
    return alignment?.text?.takeIf { recoveredWordsInFirstTranscript && allSteadyOverlapsConfirmed }
        ?: gap.mergeAtOriginalPosition(firstTranscript, pieces, overlap, recoveredSteadySpanIds)
}

/** Keeps a recovered steady piece at its recorded position even when its words also occur in the first transcript. */
private fun ConversationDictationSecondHearing.Request.mergeRecoveredSteadyPieces(pieces: List<Span>): String {
    val recoveredPositions = pieces.indices.filter { pieces[it].id in recoveredSteadySpanIds }.toSet()
    val recoveredPosition = recoveredPositions.singleOrNull()
    if (recoveredPosition != null) {
        val following = pieces.getOrNull(recoveredPosition + 1)
        val otherPieces = pieces.filterIndexed { index, _ -> index != recoveredPosition }.map(Span::text)
        val alignment = ConversationDictationGapAlignment.find(firstTranscript, otherPieces, recoveredPositions)
        val range = alignment?.firstTranscriptRange
        if (range != null) {
            val recovered = pieces[recoveredPosition]
            val overlap =
                following?.let {
                    ConversationDictationGapAlignment.recoveredOverlap(firstTranscript, range, recovered.text, it.text)
                }
            return ConversationDictationSecondHearing
                .ReleasedGap(recoveredPosition, range)
                .mergeAtOriginalPosition(firstTranscript, pieces, overlap = overlap)
        }
    }
    return preserveConversationDictationWords(firstTranscript, pieces.map(Span::text), recoveredPositions)
}

/** The new reading may shorten the original gap at its right edge when both spans show their place in the first. */
private fun ConversationDictationSecondHearing.ReleasedGap.recoveredOverlap(
    first: String,
    alignment: ConversationDictationGapAlignment,
    pieces: List<Span>,
): RecoveredOverlap? {
    val recovered = pieces.getOrNull(position)?.takeIf { it.id == recoveredSpanId } ?: return null
    val following = pieces.getOrNull(position + 1) ?: return null
    val remaining = alignment.firstTranscriptRange ?: return null
    if (remaining.first != firstTranscriptRange.first || remaining.last >= firstTranscriptRange.last) return null
    return ConversationDictationGapAlignment.recoveredOverlap(
        first,
        (remaining.last + 1)..firstTranscriptRange.last,
        recovered.text,
        following.text,
    )
}

/** Keeps each side of the released gap separate unless the recovered span is confirmed to belong inside it. */
private fun ConversationDictationSecondHearing.ReleasedGap.mergeAtOriginalPosition(
    first: String,
    pieces: List<Span>,
    overlap: RecoveredOverlap?,
    independentSpanIds: Set<Long> = emptySet(),
): String {
    val before =
        pieces.take(position).preservingFirstWords(
            first.substring(0, firstTranscriptRange.first),
            independentSpanIds,
        )
    val gap = first.substring(firstTranscriptRange)
    val recovered = pieces.getOrNull(position)?.takeIf { overlap != null }
    val afterPosition = if (recovered == null) position else position + 1
    val after =
        pieces.drop(afterPosition).preservingFirstWords(
            first.substring(firstTranscriptRange.last + 1),
            independentSpanIds,
        )
    val filled =
        when {
            overlap == null || recovered == null -> gap
            position == 0 -> overlap.mergeWithoutKnownOpening(first, firstTranscriptRange, recovered.text)
            else -> preserveConversationDictationWords(gap, recovered.text)
        }
    return ConversationDictationGapAlignment.joinReleasedGap(before, filled, after)
}

private fun List<Span>.preservingFirstWords(
    first: String,
    independentSpanIds: Set<Long>,
): String {
    val independentPositions = indices.filter { this[it].id in independentSpanIds }.toSet()
    return if (independentPositions.isEmpty()) {
        preserveConversationDictationWords(first, joinedDictation())
    } else {
        preserveConversationDictationWords(first, map(Span::text), independentPositions)
    }
}
