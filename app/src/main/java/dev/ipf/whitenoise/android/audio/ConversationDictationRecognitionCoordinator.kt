package dev.ipf.whitenoise.android.audio

/** Main-thread owner of recognized spans and the retry budget of one newly captured input. */
internal class ConversationDictationRecognitionCoordinator {
    internal sealed interface FailureResolution {
        /** The chunk held no speech and was released, so the dictation goes on without it. */
        data object ConfirmedSilence : FailureResolution

        data object Exhausted : FailureResolution

        data class Retained(
            val requeued: Boolean,
            /** The audio starts over in smaller requests, which need time of their own. */
            val inPieces: Boolean = false,
        ) : FailureResolution
    }

    internal data class Span(
        val id: Long,
        val text: String,
    )

    internal data class Snapshot(
        val spans: List<Span>,
        val nextProviderSpanId: Long,
        val secondHearing: ConversationDictationSecondHearing = ConversationDictationSecondHearing(),
        val voiceLevel: Float = 0f,
        val heldHearings: ConversationDictationHeldHearings = ConversationDictationHeldHearings(),
    )

    private val spans = mutableListOf<Span>()
    private var nextProviderSpanId = -1L
    private var retry: Retry? = null
    private var heldHearings = ConversationDictationHeldHearings()

    /** Changes when a request starts over in pieces, and when the last of them is settled. */
    var secondHearing = ConversationDictationSecondHearing()

    /** How loud the latest audio was that gave words, 0..1. Zero before there was any. */
    var voiceLevel = 0f

    private data class Retry(
        var chunkId: Long?,
        var version: String?,
        var attempts: Int = 0,
        var fullyFedBlanks: Int = 0,
        var capacityAttempts: Int = 0,
        var contextAttempted: Boolean = false,
    )

    val transcript: String
        get() {
            val current = secondHearing.bestOf(spans, nextProviderSpanId)
            return heldHearings.render(current, nextProviderSpanId).joinedDictation()
        }

    val recognizedSpans: List<Span> get() = spans
    val hasDeferredRetry: Boolean get() = heldHearings.hasDeferredRetry

    /** A split still has work, either in the current hearing or in a completed hearing with audio set aside. */
    val hasUnresolvedSplitAudio: Boolean get() = secondHearing.inProgress || heldHearings.awaitsRecovery

    /** Whether this exact chunk must survive another blank answer. */
    fun hasHeldPiece(chunkId: Long): Boolean {
        val inCurrentHearing = secondHearing.deferredPieces.any { it.chunkId == chunkId }
        return inCurrentHearing || heldHearings.contains(chunkId)
    }

    /** Resolves the current hearing and lets ready audio run before exposing held pieces for Retry. */
    fun settledThrough(
        sample: Long,
        session: ConversationDictationRecognitionSession? = null,
    ): Boolean {
        if (secondHearing.endsAt(sample)) {
            val hearing = secondHearing.releaseCoveredPieces(session, spans, voiceLevel)
            if (hearing.deferredPieces.isEmpty()) {
                val best = hearing.bestOf(spans, nextProviderSpanId, complete = true).toList()
                spans.clear()
                spans.addAll(best)
            } else {
                heldHearings = heldHearings.append(hearing, spans.size)
            }
            secondHearing = hearing.ended
        }
        if (secondHearing.inProgress || !heldHearings.awaitsRecovery || session?.hasSealedCallerAudio() == true) {
            return true
        }
        heldHearings = heldHearings.requeue(session)
        return false
    }

    /**
     * Useful provisional text on a failed PCM settlement never changes recognized ownership. During a second hearing
     * any text already kept takes precedence while the audio can still be retried. A removed chat has no audio Retry.
     */
    fun provisionalTranscript(
        request: ConversationDictationAudioRequest?,
        text: String,
        includeUnsettledSplitWords: Boolean = false,
    ): String {
        if (secondHearing.inProgress && !includeUnsettledSplitWords) {
            val recognized = transcript
            if (recognized.isNotBlank()) return recognized
        }
        val retained = if (request?.replacedSpanId == spans.lastOrNull()?.id) spans.dropLast(1) else spans
        val withProvisional = secondHearing.bestOf(retained + Span(nextProviderSpanId, text), nextProviderSpanId)
        return heldHearings.render(withProvisional, nextProviderSpanId).joinedDictation()
    }

    /** Context replaces exactly the last recognized span, including corrections and punctuation. */
    fun accept(
        settlement: ConversationDictationAudioSettlement,
        session: ConversationDictationRecognitionSession? = null,
    ): Boolean {
        val replacement = settlement.replacedSpanId
        if (replacement != null && spans.lastOrNull()?.id != replacement) return false
        if (replacement != null) spans.removeAt(spans.lastIndex)
        val span = Span(settlement.spanId, settlement.transcript)
        retry = null
        val recovered = heldHearings.recover(span, spans)
        if (recovered != null) {
            heldHearings = recovered
            return settledThrough(settlement.lastSampleExclusive, session)
        }
        spans += span
        return settledThrough(settlement.lastSampleExclusive, session)
    }

    fun acceptProviderMicrophone(text: String) {
        spans += Span(nextProviderSpanId--, text.trim())
        retry = null
    }

    /**
     * A changed request version does not grant fresh attempts to the same unresolved input.
     * A failure before any chunk was claimed charges the held retry, whose chunk is still queued next.
     * The first claim of a pending piece inherits startup failures, including on Retry of a completed hearing.
     */
    fun recordFailure(
        chunkId: Long?,
        version: String?,
        capacity: Boolean,
        fullyFedBlank: Boolean = false,
    ): Int {
        val current =
            retry?.takeIf {
                chunkId == null ||
                    it.chunkId == chunkId ||
                    it.chunkId == null &&
                    (secondHearing.inProgress || hasHeldPiece(chunkId))
            } ?: Retry(chunkId, version).also { retry = it }
        if (chunkId != null && current.chunkId == null) {
            current.chunkId = chunkId
            current.version = version
        }
        if (chunkId != null && current.version != version) {
            // A changed byte request keeps its semantic failure budget but starts fresh capacity pacing.
            current.version = version
            current.capacityAttempts = 0
        }
        current.attempts += 1
        if (fullyFedBlank) current.fullyFedBlanks += 1
        if (capacity) current.capacityAttempts += 1
        return current.attempts
    }

    val capacityAttempts: Int get() = retry?.capacityAttempts ?: 0
    val failureAttempts: Int get() = retry?.attempts ?: 0
    val fullyFedBlanks: Int get() = retry?.fullyFedBlanks ?: 0

    fun tryContextOnce(
        chunkId: Long,
        action: () -> Boolean,
    ): Boolean {
        val current = retry?.takeIf { it.chunkId == chunkId }
        return if (current == null || current.contextAttempted) {
            false
        } else {
            val started = action()
            if (started) current.contextAttempted = true
            started
        }
    }

    /** One normalized policy for blank finals, NoMatch, NoSpeech, and retryable provider faults. */
    internal data class FailureInput(
        val session: ConversationDictationRecognitionSession?,
        val empty: Boolean,
        /** False once Paste, Send or the silence timer ended the recording. */
        val recordingOpen: Boolean,
        val callerAudioPending: Boolean,
        val countInputRetry: Boolean,
        val capacityFailure: Boolean,
        val maxRetries: Int,
        /** False once second hearings took as long as they may after Paste, Send or the silence timer. */
        val allowsSecondHearing: Boolean,
    ) {
        /** The provider finished reading the whole chunk without finding a word in it. */
        val heardInFull: Boolean get() = empty && session?.callerAudioConsumedAll() == true
    }

    fun resetFailure() {
        retry = null
    }

    /** Everything a retained recording needs to continue where it stopped. */
    fun snapshot(): Snapshot = Snapshot(spans.toList(), nextProviderSpanId, secondHearing, voiceLevel, heldHearings)

    /** Continues from [snapshot] with a fresh retry budget. */
    fun restore(snapshot: Snapshot) {
        spans.clear()
        spans.addAll(snapshot.spans)
        nextProviderSpanId = snapshot.nextProviderSpanId
        secondHearing = snapshot.secondHearing
        voiceLevel = snapshot.voiceLevel
        heldHearings = snapshot.heldHearings
        retry = null
    }

    /** Forgets every span and retry, so the next dictation starts empty. */
    fun reset() {
        spans.clear()
        nextProviderSpanId = -1L
        secondHearing = ConversationDictationSecondHearing()
        voiceLevel = 0f
        heldHearings = ConversationDictationHeldHearings()
        retry = null
    }
}

/** Whether the request's replacement context still refers to the last recognized span. */
internal fun ConversationDictationRecognitionCoordinator.canAccept(replacedSpanId: Long?): Boolean =
    replacedSpanId == null || recognizedSpans.lastOrNull()?.id == replacedSpanId
