package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionCoordinator.Span

/** Knows which audio is recognized again in pieces, and chooses between the two transcripts of that audio. */
internal data class ConversationDictationSecondHearing(
    private val request: Request? = null,
    /** Audio before this sample was already heard in pieces, so it is never split a second time. */
    private val heardThrough: Long = request?.throughSample ?: 0L,
) {
    /** One request that is being recognized again, because its first transcript missed words. */
    internal data class Request(
        val firstTranscript: String,
        val throughSample: Long,
        val spansBefore: Int,
        val preserveFirstWords: Boolean = false,
        /** How many pieces had words before each one with a voice in it that never returned a word. */
        val gaps: Set<Int> = emptySet(),
        /** A silent piece leaves no span to anchor the next gap. */
        val silentAfter: Int? = null,
        val deferredPieces: List<DeferredPiece> = emptyList(),
        val releasedGap: ReleasedGap? = null,
        /** Whether the first transcript already contains the words heard on Retry. */
        val recoveredWordsInFirstTranscript: Boolean = true,
    )

    /** The words for a settled piece whose PCM can no longer be replayed. */
    internal data class ReleasedGap(
        val position: Int,
        val firstTranscriptRange: IntRange,
    )

    internal data class DeferredPiece(
        val chunkId: Long,
        val spanIndex: Int,
        /** Null when the piece waits for transcript alignment. Otherwise it waits for a voice comparison. */
        val steadyPeak: Float?,
        val retrying: Boolean = false,
    )

    val deferredPieces: List<DeferredPiece> get() = request?.deferredPieces.orEmpty()

    /** Repositions this hearing when words are inserted back into a preceding request. */
    fun shiftedAfterInsertion(): ConversationDictationSecondHearing =
        copy(
            request =
                request?.let { active ->
                    active.copy(
                        spansBefore = active.spansBefore + 1,
                        deferredPieces = deferredPieces.map { it.copy(spanIndex = it.spanIndex + 1) },
                    )
                },
        )

    /** Whether pieces of a request still wait for an answer. */
    val inProgress: Boolean get() = request != null

    /** Whether [chunk] was never split and no other request is being heard again. */
    fun canSplit(chunk: ConversationDictationAudioChunk): Boolean = request == null && chunk.firstSample >= heardThrough

    /** Whether [chunk] already is a piece, whose limits must stay as they are in every further attempt. */
    fun isPiece(chunk: ConversationDictationAudioChunk): Boolean = chunk.lastSampleExclusive <= heardThrough

    /**
     * Marks the place after [spans] as a piece that never returned a word. Null means that the first transcript has
     * no words for that place, or that nothing shows which of its words belong there. Nothing shows it for the second
     * of two such pieces in a row, because the words may all belong to the one before.
     */
    fun missedPiece(spans: List<Span>): ConversationDictationSecondHearing? {
        val gap = spans.size - (request?.spansBefore ?: 0)
        val missed = request?.takeIf { gap !in it.gaps && gap != it.silentAfter }?.run { copy(gaps = gaps + gap) }
        val filled =
            missed
                ?.takeIf { conversationDictationLetterCount(it.firstTranscript) > 0f }
                ?.filled(spans, endNeedsWords = true)
        return filled?.let { copy(request = missed) }
    }

    /** Keeps the PCM while later pieces establish word coverage or a voice level. */
    fun deferPiece(
        chunkId: Long,
        spanIndex: Int,
        steadyPeak: Float? = null,
    ): ConversationDictationSecondHearing {
        val active = checkNotNull(request)
        val piece = DeferredPiece(chunkId, spanIndex, steadyPeak)
        return copy(request = active.copy(deferredPieces = deferredPieces + piece))
    }

    /** Finds the first-hearing words that cover the held voiced piece. */
    fun releasedGap(
        piece: DeferredPiece,
        spans: List<Span>,
    ): ReleasedGap? {
        val active = request ?: return null
        val position = piece.spanIndex - active.spansBefore
        if (active.gaps.singleOrNull() != position) return null
        val alignment =
            ConversationDictationGapAlignment.find(
                active.firstTranscript,
                spans.drop(active.spansBefore).map(Span::text),
                active.gaps,
                keepAudioForSharedSingleWord = true,
            )
        return alignment?.firstTranscriptRange?.let { ReleasedGap(position, it) }
    }

    /** Keeps track of the pieces the buffer returned to Retry, in their original order. */
    fun settledDeferredPiece(
        piece: DeferredPiece,
        covered: Boolean,
        releasedGap: ReleasedGap? = null,
    ): ConversationDictationSecondHearing {
        val active = checkNotNull(request)
        val remaining =
            if (covered) {
                deferredPieces - piece
            } else {
                deferredPieces.map { if (it == piece) it.copy(retrying = true) else it }
            }
        return copy(request = active.copy(deferredPieces = remaining, releasedGap = releasedGap ?: active.releasedGap))
    }

    /** The first returned piece now has words. Move later insertion points to make room for its span. */
    fun recoveredDeferredPiece(
        piece: DeferredPiece,
        text: String,
    ): ConversationDictationSecondHearing {
        val active = checkNotNull(request)
        val gap = piece.spanIndex - active.spansBefore
        val shiftedGaps =
            active.gaps
                .filterNot { it == gap && piece.steadyPeak == null }
                .mapTo(mutableSetOf()) { if (it > gap) it + 1 else it }
        val followingPieces = deferredPieces.dropWhile { it != piece }.drop(1)
        return copy(
            request =
                active.copy(
                    deferredPieces =
                        deferredPieces.takeWhile { it != piece } +
                            followingPieces.map { it.copy(spanIndex = it.spanIndex + 1) },
                    gaps = shiftedGaps,
                    preserveFirstWords = true,
                    recoveredWordsInFirstTranscript =
                        active.recoveredWordsInFirstTranscript &&
                            conversationDictationKeepsWords(active.firstTranscript, text),
                    releasedGap =
                        active.releasedGap?.let { if (gap < it.position) it.copy(position = it.position + 1) else it },
                ),
        )
    }

    /** Records a released silent piece that supplied no words for the next piece to match. */
    fun skippedSilence(spanCount: Int): ConversationDictationSecondHearing {
        val active = request ?: return this
        return copy(request = active.copy(silentAfter = spanCount - active.spansBefore))
    }

    /** Whether audio settled up to [sample] includes the last piece. */
    fun endsAt(sample: Long): Boolean = request != null && sample >= request.throughSample

    /** The second hearing is over, and its audio stays marked as heard. */
    val ended get() = copy(request = null)

    /**
     * The pieces replace the first transcript of the same audio only when they hold at least as much text, together
     * with what the first transcript fills in for the ones that missed a voice. Recovery keeps words from both
     * hearings while any piece remains, or if later pieces make a previously released gap impossible to fill.
     */
    fun bestOf(
        spans: List<Span>,
        unusedSpanId: Long,
        complete: Boolean = false,
    ): List<Span> {
        if (request == null) return spans
        val before = spans.take(request.spansBefore)
        val pieces = spans.drop(request.spansBefore)
        val first = Span(pieces.lastOrNull()?.id ?: unusedSpanId, request.firstTranscript)
        val text = request.bestTranscript(spans, pieces, keepBothReadings = !complete || request.preserveFirstWords)
        return text?.let { before + first.copy(text = it) } ?: spans
    }
}

/** Selects replacement text for the request, or null when the recognized spans already have the best reading. */
private fun ConversationDictationSecondHearing.Request.bestTranscript(
    spans: List<Span>,
    pieces: List<Span>,
    keepBothReadings: Boolean,
): String? {
    val filled = takeIf { gaps.isNotEmpty() }?.filled(spans, preserveBothReadings = keepBothReadings)
    if (keepBothReadings && releasedGap != null) {
        return filled?.takeIf { recoveredWordsInFirstTranscript }
            ?: releasedGap.mergeAtOriginalPosition(firstTranscript, pieces)
    }
    val pieceText = pieces.joinedDictation()
    val firstLength = conversationDictationLetterCount(firstTranscript)
    val shorter = conversationDictationLetterCount(filled ?: pieceText) < firstLength
    val unresolvedGap = gaps.isNotEmpty() && (filled == null || shorter)
    return when {
        keepBothReadings || unresolvedGap ->
            filled?.takeIf { keepBothReadings } ?: preserveConversationDictationWords(firstTranscript, pieceText)
        shorter -> firstTranscript
        else -> filled
    }
}

/** Later PCM adds words on either side of the released piece, preserving repetitions across it. */
private fun ConversationDictationSecondHearing.ReleasedGap.mergeAtOriginalPosition(
    first: String,
    pieces: List<Span>,
): String {
    val before =
        preserveConversationDictationWords(
            first.substring(0, firstTranscriptRange.first),
            pieces.take(position).joinedDictation(),
        )
    val after =
        preserveConversationDictationWords(
            first.substring(firstTranscriptRange.last + 1),
            pieces.drop(position).joinedDictation(),
        )
    return ConversationDictationGapAlignment.joinReleasedGap(before, first.substring(firstTranscriptRange), after)
}

/** The texts of the pieces among [spans] with every gap filled, or null when a place is unknown. */
private fun ConversationDictationSecondHearing.Request.filled(
    spans: List<Span>,
    endNeedsWords: Boolean = false,
    preserveBothReadings: Boolean = preserveFirstWords,
): String? =
    fillConversationDictationGaps(
        firstTranscript,
        spans.drop(spansBefore).map(Span::text),
        gaps,
        endNeedsWords,
        preserveBothReadings = preserveBothReadings,
    )

/**
 * Whether this audio is as loud from start to end as a fan is, so that not even one short word can be in it. Audio that
 * could not be measured is not.
 */
internal fun ConversationDictationAudioChunk.isSteadyNoise() = conversationDictationVoice(pcm)?.steady == true

/** Measures blank audio eligible for a second hearing as separate requests. */
internal fun ConversationDictationSecondHearing.hasUnheardVoice(request: ConversationDictationAudioRequest?) =
    request
        ?.takeIf { it.allowsSplitting }
        ?.chunk
        ?.takeIf { it.isLongEnoughToSplit && canSplit(it) }
        ?.let { conversationDictationVoice(it.pcm)?.saysMoreThan("") } == true

/** Sends the chunk of [session] again in smaller requests, at most once for any audio. */
internal fun ConversationDictationRecognitionCoordinator.hearAgainInPieces(
    session: ConversationDictationRecognitionSession,
    firstTranscript: String,
): Boolean {
    val chunk = session.callerAudioRequest()?.chunk?.takeIf(secondHearing::canSplit) ?: return false
    val evidence = session.retryCallerAudioInPieces() ?: return false
    val nearbyPause = evidence == ConversationDictationPauseEvidence.NearbyBackground
    secondHearing =
        ConversationDictationSecondHearing(
            ConversationDictationSecondHearing.Request(
                firstTranscript,
                chunk.lastSampleExclusive,
                recognizedSpans.size,
                preserveFirstWords = nearbyPause && firstTranscript.isNotBlank(),
            ),
        )
    resetFailure()
    return true
}

/** The spans in order, as one text. */
internal fun List<Span>.joinedDictation() = fold("") { all, span -> appendConversationDictationSegment(all, span.text) }
