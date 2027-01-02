package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionCoordinator.Span

/** Retains completed hearings whose exact PCM has to wait for Retry while later requests can still be heard. */
internal class ConversationDictationHeldHearings private constructor(
    private val entries: List<Entry>,
) {
    constructor() : this(emptyList())

    private data class Entry(
        val hearing: ConversationDictationSecondHearing,
        val spanEnd: Int,
    )

    val hasDeferredRetry: Boolean
        get() = entries.any { entry -> entry.hearing.deferredPieces.any { it.retrying } }

    /** Whether a captured chunk still belongs to a completed hearing. */
    fun contains(chunkId: Long): Boolean =
        entries.any { entry ->
            entry.hearing.deferredPieces.any { it.chunkId == chunkId }
        }

    /** Saves a completed hearing with the end of its segment in the recognized spans. */
    fun append(
        hearing: ConversationDictationSecondHearing,
        spanEnd: Int,
    ): ConversationDictationHeldHearings = ConversationDictationHeldHearings(entries + Entry(hearing, spanEnd))

    /** Renders each hearing against the spans from its own request. */
    fun render(
        spans: List<Span>,
        unusedSpanId: Long,
    ): List<Span> =
        entries.asReversed().fold(spans) { current, (hearing, end) ->
            hearing.bestOf(current.take(end), unusedSpanId, complete = hearing.deferredPieces.isEmpty()) +
                current.drop(end)
        }

    /** Put the earliest held audio first, after all ready audio has been attempted. */
    fun requeue(session: ConversationDictationRecognitionSession?): ConversationDictationHeldHearings =
        ConversationDictationHeldHearings(
            entries
                .asReversed()
                .map { entry ->
                    var hearing = entry.hearing
                    for (piece in hearing.deferredPieces.asReversed()) {
                        if (piece.retrying) continue
                        if (session?.settleDeferredCallerAudioPiece(piece.chunkId, covered = false) == true) {
                            hearing = hearing.settledDeferredPiece(piece, covered = false)
                        }
                    }
                    entry.copy(hearing = hearing)
                }.asReversed(),
        )

    /** Adds the recovered span at its original place and makes room in each subsequent hearing. */
    fun recover(
        span: Span,
        spans: MutableList<Span>,
    ): ConversationDictationHeldHearings? {
        val index = entries.indexOfFirst { entry -> entry.hearing.deferredPieces.any { it.chunkId == span.id } }
        if (index < 0) return null
        val hearing = entries[index].hearing
        val piece = hearing.deferredPieces.first { it.chunkId == span.id }
        spans.add(piece.spanIndex, span)
        val following = spans.subList(piece.spanIndex + 1, entries[index].spanEnd + 1)
        val recovered = hearing.recoveredDeferredPiece(piece, span.text, following)
        return ConversationDictationHeldHearings(
            entries.mapIndexed { position, entry ->
                when {
                    position == index -> Entry(recovered, entry.spanEnd + 1)
                    position > index ->
                        Entry(entry.hearing.shiftedAfterInsertion(), entry.spanEnd + 1)
                    else -> entry
                }
            },
        )
    }

    val awaitsRecovery: Boolean get() = entries.any { it.hearing.deferredPieces.isNotEmpty() }
}

/** Releases covered audio and preserves every piece whose coverage remains uncertain. */
internal fun ConversationDictationSecondHearing.releaseCoveredPieces(
    session: ConversationDictationRecognitionSession?,
    spans: List<Span>,
    voiceLevel: Float,
): ConversationDictationSecondHearing =
    deferredPieces.fold(this) { hearing, piece ->
        val gap = if (piece.steadyPeak == null) hearing.releasedGap(piece, spans) else null
        val covered = piece.steadyPeak?.let { conversationDictationIsRoomNoise(it, voiceLevel) } ?: (gap != null)
        if (covered && session?.settleDeferredCallerAudioPiece(piece.chunkId, covered = true) == true) {
            hearing.settledDeferredPiece(piece, covered = true, releasedGap = gap)
        } else {
            hearing
        }
    }
