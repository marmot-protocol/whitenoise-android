package dev.ipf.whitenoise.android.audio

/** A provider request distinguishes newly owned samples from previously recognized context. */
internal data class ConversationDictationAudioRequest(
    val chunk: ConversationDictationAudioChunk,
    val replayParts: List<ConversationDictationAudioChunk> = emptyList(),
    val replacedSpanId: Long? = null,
    val allowsSplitting: Boolean = false,
) {
    val pcmParts: List<ConversationDictationAudioChunk> get() = replayParts + chunk
    val version: String get() = "${chunk.chunkId}:${chunk.pcm.size}:${replacedSpanId ?: 0L}"
}

/** The only transcript edit permitted by an acknowledged, fully supplied request. */
internal data class ConversationDictationAudioSettlement(
    val spanId: Long,
    val replacedSpanId: Long?,
    val transcript: String,
    /** End of the newly covered audio, which tells whether this was the last piece of a split request. */
    val lastSampleExclusive: Long = 0L,
)

/** Releases an acknowledged chunk without retaining a recognized span. */
internal fun ConversationDictationAudioChunkBuffer.acknowledge(chunkId: Long): Boolean =
    synchronized(this) {
        val chunk = inFlight.remove(chunkId) ?: return@synchronized false
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId)
        bufferedBytes -= chunk.pcm.size
        chunk.pcm.fill(0)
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

        val contiguous: Boolean =
            parts.zipWithNext().all { (left, right) -> left.lastSampleExclusive == right.firstSample }

        /** Returns true when this contiguous request ends immediately before [sample]. */
        fun continuesAt(sample: Long): Boolean = contiguous && parts.last().lastSampleExclusive == sample
    }

    private var anchor: Anchor? = null
    private var contextChunkId: Long? = null
    private var rejectedReplayChunkId: Long? = null
    private var activeRequest: ConversationDictationAudioRequest? = null
    private var pendingLeading: ByteArray? = null

    /** Registers a live-streamed segment once capture seals it into inFlight. */
    fun attachLiveChunk(chunk: ConversationDictationAudioChunk): ConversationDictationAudioRequest =
        synchronized(buffer) {
            ConversationDictationAudioRequest(chunk, allowsSplitting = !buffer.retainAnchor).also {
                contextChunkId = null
                activeRequest = it
            }
        }

    /** Claims one new chunk with its exact optional replay span once [followingBytes] of successor audio exist. */
    fun pollRequest(followingBytes: Int = 0): ConversationDictationAudioRequest? =
        synchronized(buffer) {
            val chunk = buffer.peekNext(followingBytes) ?: return@synchronized null
            val previous =
                anchor?.takeIf {
                    contextChunkId == chunk.chunkId && (followingBytes == 0 || it.continuesAt(chunk.firstSample))
                }
            if (previous == null) contextChunkId = null
            ConversationDictationAudioRequest(
                chunk,
                replayParts = previous?.parts.orEmpty(),
                replacedSpanId = previous?.spanId,
                allowsSplitting = !buffer.retainAnchor,
            ).also {
                buffer.claimNext(chunk)
                activeRequest = it
            }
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
    ): ConversationDictationEdgeContext? =
        synchronized(buffer) {
            if (request !== activeRequest) return@synchronized null
            val leading = ByteArray(edges.leadingBytes)
            val previous = anchor
            if (request.replayParts.isNotEmpty()) {
                val replayed = previous?.leading?.takeIf { previous.parts == request.replayParts }
                replayed?.let { copyRightAligned(listOf(it), leading) }
            } else {
                val last = previous?.parts?.last()
                if (previous != null && last?.lastSampleExclusive == request.chunk.firstSample) {
                    val sources =
                        if (previous.contiguous) {
                            listOfNotNull(previous.leading) + previous.parts.map { it.pcm }
                        } else {
                            listOf(last.pcm)
                        }
                    copyRightAligned(sources, leading)
                }
            }
            pendingLeading?.fill(0)
            pendingLeading = leading.copyOf()
            ConversationDictationEdgeContext(leading, buffer.copyFollowing(request.chunk, edges.trailingBytes))
        }

    /** Read-only admission lets the feeder retire its lease before requeueing. */
    fun canRetryWithContext(
        request: ConversationDictationAudioRequest,
        requireContiguous: Boolean = false,
    ): Boolean =
        synchronized(buffer) {
            val previous = anchor
            val fits =
                previous != null &&
                    request.replacedSpanId == null &&
                    (!requireContiguous || previous.continuesAt(request.chunk.firstSample)) &&
                    previous.bytes + request.chunk.pcm.size <= buffer.requestBytes
            fits && request === activeRequest && rejectedReplayChunkId != request.chunk.chunkId
        }

    /** Only a whole recognized span can be replayed inside the provider request ceiling. */
    fun retryWithContext(
        request: ConversationDictationAudioRequest,
        requireContiguous: Boolean = false,
    ): Boolean =
        synchronized(buffer) {
            if (!canRetryWithContext(request, requireContiguous)) return@synchronized false
            contextChunkId = request.chunk.chunkId
            buffer.retry(request.chunk.chunkId)
        }

    /** Settles new coverage and either replaces the whole span or preserves exact unchanged replay. */
    @Suppress("ReturnCount")
    fun acknowledge(
        request: ConversationDictationAudioRequest,
        transcript: String,
    ): ConversationDictationAudioSettlement? =
        synchronized(buffer) {
            val chunk = buffer.inFlight[request.chunk.chunkId] ?: return@synchronized null
            if (request !== activeRequest || transcript.isBlank() || !matchesReplay(request)) {
                return@synchronized null
            }
            buffer.inFlight.remove(chunk.chunkId)
            buffer.clearSealedLiveOwnership(chunk.chunkId)
            val normalized = transcript.trim()
            val previous = anchor
            if (!buffer.retainAnchor) {
                return@synchronized acknowledgeUnanchored(chunk, request.replacedSpanId, normalized)
            }
            val unchanged = previous != null && request.replacedSpanId != null && normalized == previous.transcript
            val latest =
                if (unchanged) {
                    requireNotNull(previous)
                } else {
                    Anchor(chunk.chunkId, normalized, request.pcmParts, pendingLeading)
                }
            releaseCoveredPcm(previous, latest, chunk, unchanged)
            if (previous?.leading != null && previous.leading !== latest.leading) previous.leading.fill(0)
            pendingLeading?.takeIf { it !== latest.leading }?.fill(0)
            pendingLeading = null
            activeRequest = null
            anchor = latest
            contextChunkId = null
            rejectedReplayChunkId = null
            buffer.bufferedBytes -=
                if (unchanged) {
                    chunk.pcm.size
                } else if (request.replacedSpanId == null) {
                    previous?.bytes ?: 0
                } else {
                    0
                }
            ConversationDictationAudioSettlement(
                latest.spanId,
                request.replacedSpanId,
                normalized,
                chunk.lastSampleExclusive,
            )
        }

    /** Releases retained PCM up to the end of an unanchored request when it matches the live replay cursor. */
    private fun acknowledgeUnanchored(
        chunk: ConversationDictationAudioChunk,
        replacedSpanId: Long?,
        normalized: String,
    ): ConversationDictationAudioSettlement {
        forgetRecognized()
        chunk.pcm.fill(0)
        buffer.bufferedBytes -= chunk.pcm.size
        return ConversationDictationAudioSettlement(
            chunk.chunkId,
            replacedSpanId,
            normalized,
            chunk.lastSampleExclusive,
        )
    }

    /**
     * A retired attempt drops its leading audio. An exact retry can keep its replay claim.
     * Coalescing unheard audio gives up the rejected replay for this chunk while keeping the recognized anchor.
     */
    fun cancelContext(
        chunkId: Long,
        preserveReplay: Boolean = false,
        rejectReplay: Boolean = false,
    ) = synchronized(buffer) {
        if (!preserveReplay && contextChunkId == chunkId) contextChunkId = null
        if (activeRequest?.chunk?.chunkId == chunkId) {
            if (rejectReplay && activeRequest?.replacedSpanId != null) rejectedReplayChunkId = chunkId
            pendingLeading?.fill(0)
            pendingLeading = null
            activeRequest = null
        }
    }

    /**
     * Wipes the recognized span kept for a replay with context. Waiting speech stays and is sent on its own later.
     *
     * Only a session that can still ask the provider may keep that span, and never more than one request of it.
     */
    fun forgetRecognized() =
        synchronized(buffer) {
            buffer.bufferedBytes -= anchor?.bytes ?: 0
            anchor?.parts?.forEach { it.pcm.fill(0) }
            anchor?.leading?.fill(0)
            pendingLeading?.fill(0)
            pendingLeading = null
            activeRequest = null
            anchor = null
            contextChunkId = null
            rejectedReplayChunkId = null
        }

    /** Returns true when [request] is the exact head request currently replaying from the ledger. */
    private fun matchesReplay(request: ConversationDictationAudioRequest): Boolean {
        val replacement = request.replacedSpanId
        if (replacement == null) return contextChunkId != request.chunk.chunkId
        val previous = anchor
        val matchingAnchor = previous != null && previous.spanId == replacement && previous.parts == request.replayParts
        return matchingAnchor && contextChunkId == request.chunk.chunkId
    }

    /** Frees PCM buffers covered by an acknowledged sample range and clears obsolete replay state. */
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

/** Copies the trailing bytes of [sources] right-aligned into [target] for leading context. */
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
