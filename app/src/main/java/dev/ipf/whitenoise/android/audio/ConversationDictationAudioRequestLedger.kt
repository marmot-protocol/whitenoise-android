package dev.ipf.whitenoise.android.audio

/** Releases an acknowledged chunk without retaining a recognized span. */
internal fun ConversationDictationAudioChunkBuffer.acknowledge(chunkId: Long): Boolean =
    synchronized(this) {
        val chunk = inFlight.remove(chunkId) ?: return@synchronized false
        requests.cancelContext(chunkId)
        bufferedBytes -= chunk.pcm.size
        true
    }

/** Recognized PCM context and exact provider-request settlement over one synchronized capture buffer. */
internal class ConversationDictationAudioRequestLedger(
    private val buffer: ConversationDictationAudioChunkBuffer,
) {
    private data class Anchor(
        val spanId: Long,
        val transcript: String,
        val parts: List<ConversationDictationAudioChunk>,
        /** Context sent before the span's first sample, so a replay of the span starts the same way. */
        val leading: ByteArray? = null,
    ) {
        val bytes: Int get() = parts.sumOf { it.pcm.size }
    }

    private class PendingLeading(
        val chunkId: Long,
        val pcm: ByteArray,
    )

    private var anchor: Anchor? = null
    private var contextChunkId: Long? = null
    private var pendingLeading: PendingLeading? = null

    /** Claims one new chunk with its exact optional replay span once [followingBytes] of successor audio exist. */
    fun pollRequest(followingBytes: Int = 0): ConversationDictationAudioRequest? =
        synchronized(buffer) {
            val chunk = buffer.poll(followingBytes) ?: return@synchronized null
            val previous = anchor?.takeIf { contextChunkId == chunk.chunkId }
            ConversationDictationAudioRequest(chunk, previous?.parts.orEmpty(), previous?.spanId)
        }

    /**
     * Copies the audio on both sides of a claimed request for a provider that settles its edges.
     *
     * Leading context is the end of the recognized span this request continues, so it exists only
     * when that span ends exactly where the request starts; a request after a gap gets silence. A
     * replay starts where its span started and gets the context that span was recognized with.
     */
    fun edgeContext(
        request: ConversationDictationAudioRequest,
        edges: ConversationDictationContextEdges,
    ): ConversationDictationEdgeContext =
        synchronized(buffer) {
            val leading = ByteArray(edges.leadingBytes)
            val previous = anchor
            if (request.replayParts.isNotEmpty()) {
                val replayed = previous?.leading?.takeIf { previous.parts == request.replayParts }
                replayed?.let { copyRightAligned(listOf(it), leading) }
            } else {
                val continues = previous?.parts?.lastOrNull()?.lastSampleExclusive == request.chunk.firstSample
                if (previous != null && continues) {
                    copyRightAligned(listOfNotNull(previous.leading) + previous.parts.map { it.pcm }, leading)
                }
                pendingLeading?.pcm?.fill(0)
                pendingLeading = PendingLeading(request.chunk.chunkId, leading.copyOf())
            }
            ConversationDictationEdgeContext(leading, buffer.copyFollowing(request.chunk, edges.trailingBytes))
        }

    /** Read-only admission lets the feeder retire its lease before requeueing. */
    fun canRetryWithContext(request: ConversationDictationAudioRequest): Boolean =
        synchronized(buffer) {
            val previous = anchor
            val fits =
                previous != null &&
                    request.replacedSpanId == null &&
                    previous.bytes + request.chunk.pcm.size <= buffer.requestBytes
            fits && buffer.inFlight[request.chunk.chunkId] === request.chunk
        }

    /** Only a whole recognized span can be replayed inside the provider request ceiling. */
    fun retryWithContext(request: ConversationDictationAudioRequest): Boolean =
        synchronized(buffer) {
            if (!canRetryWithContext(request)) return@synchronized false
            contextChunkId = request.chunk.chunkId
            buffer.retry(request.chunk.chunkId)
        }

    /** Settles new coverage and either replaces the whole span or preserves exact unchanged replay. */
    fun acknowledge(
        request: ConversationDictationAudioRequest,
        transcript: String,
    ): ConversationDictationAudioSettlement? =
        synchronized(buffer) {
            val chunk = buffer.inFlight[request.chunk.chunkId] ?: return@synchronized null
            if (chunk !== request.chunk || transcript.isBlank() || !matchesReplay(request)) {
                return@synchronized null
            }
            buffer.inFlight.remove(chunk.chunkId)
            val normalized = transcript.trim()
            val previous = anchor
            val unchanged = previous != null && request.replacedSpanId != null && normalized == previous.transcript
            val latest =
                if (unchanged) {
                    requireNotNull(previous)
                } else {
                    Anchor(chunk.chunkId, normalized, request.pcmParts, leadingFor(request, previous))
                }
            releaseCoveredPcm(previous, latest, chunk, unchanged)
            if (previous?.leading != null && previous.leading !== latest.leading) previous.leading.fill(0)
            pendingLeading?.takeIf { it.pcm !== latest.leading }?.pcm?.fill(0)
            pendingLeading = null
            anchor = latest
            contextChunkId = null
            buffer.bufferedBytes -=
                if (unchanged) {
                    chunk.pcm.size
                } else if (request.replacedSpanId == null) {
                    previous?.bytes ?: 0
                } else {
                    0
                }
            ConversationDictationAudioSettlement(latest.spanId, request.replacedSpanId, normalized)
        }

    /** A retired attempt drops its leading audio. An exact retry can keep its replay claim. */
    fun cancelContext(
        chunkId: Long,
        preserveReplay: Boolean = false,
    ) =
        synchronized(buffer) {
            if (!preserveReplay && contextChunkId == chunkId) contextChunkId = null
            if (pendingLeading?.chunkId == chunkId) {
                pendingLeading?.pcm?.fill(0)
                pendingLeading = null
            }
        }

    /** Volatile recognized context is wiped with the capture it belongs to. */
    fun discard() =
        synchronized(buffer) {
            anchor?.parts?.forEach { it.pcm.fill(0) }
            anchor?.leading?.fill(0)
            pendingLeading?.pcm?.fill(0)
            pendingLeading = null
            anchor = null
            contextChunkId = null
        }

    private fun matchesReplay(request: ConversationDictationAudioRequest): Boolean {
        val replacement = request.replacedSpanId
        if (replacement == null) return contextChunkId != request.chunk.chunkId
        val previous = anchor
        val matchingAnchor = previous != null && previous.spanId == replacement && previous.parts == request.replayParts
        return matchingAnchor && contextChunkId == request.chunk.chunkId
    }

    /** A replacement keeps its span's start; new coverage keeps the context sent with it. */
    private fun leadingFor(
        request: ConversationDictationAudioRequest,
        previous: Anchor?,
    ): ByteArray? =
        if (request.replacedSpanId != null) {
            previous?.leading
        } else {
            pendingLeading?.takeIf { it.chunkId == request.chunk.chunkId }?.pcm
        }

    private fun copyRightAligned(
        sources: List<ByteArray>,
        target: ByteArray,
    ) {
        var end = target.size
        for (source in sources.asReversed()) {
            if (end == 0) break
            val take = minOf(end, source.size)
            source.copyInto(target, destinationOffset = end - take, startIndex = source.size - take)
            end -= take
        }
    }

    private fun releaseCoveredPcm(
        previous: Anchor?,
        latest: Anchor,
        chunk: ConversationDictationAudioChunk,
        unchanged: Boolean,
    ) {
        if (unchanged) {
            chunk.pcm.fill(0)
        } else {
            previous
                ?.parts
                ?.filterNot { retained -> latest.parts.any { it === retained } }
                ?.forEach { it.pcm.fill(0) }
        }
    }
}
