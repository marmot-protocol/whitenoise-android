package dev.ipf.whitenoise.android.audio

import java.util.ArrayDeque

private const val DEFAULT_DICTATION_CHUNK_BYTES = 480_000
private const val DEFAULT_DICTATION_REQUEST_BYTES = 960_000

/**
 * Thread-safe bounded storage between continuous microphone capture and serial provider requests.
 *
 * Bytes remain accounted while queued or in flight and are released only after a final result is
 * acknowledged. A rejected append changes no state, so callers can stop capture visibly instead of
 * silently dropping a partial read.
 */
@Suppress("TooManyFunctions")
internal class ConversationDictationAudioChunkBuffer(
    private val sessionId: Long,
    private val chunkBytes: Int = DEFAULT_DICTATION_CHUNK_BYTES,
    internal val requestBytes: Int = DEFAULT_DICTATION_REQUEST_BYTES,
    private val maxBufferedBytes: Int = MAX_DICTATION_BUFFER_BYTES,
    private val minimumTailBytes: Int = 0,
    internal val retainAnchor: Boolean = true,
    private val memory: ConversationDictationAudioMemory = ConversationDictationAudioMemory.shared,
) {
    // Room for more chunks than a recording can have, so that putting one back never has to find memory first.
    private val queued = ArrayDeque<ConversationDictationAudioChunk>(MAX_DICTATION_BUFFER_SECONDS)
    internal val inFlight = mutableMapOf<Long, ConversationDictationAudioChunk>()
    private val current = ByteArray(chunkBytes)
    private val heldPieces = ArrayList<ConversationDictationAudioChunk>(3)

    // With no replay anchor a live stream must protect short tails before closing the pipe.
    private val rotationLookaheadBytes = if (retainAnchor) 0 else minimumTailBytes
    private var rotationAt = chunkBytes - rotationLookaheadBytes

    // A retry can split the active buffer before rotation. Keep the end of the last voiced read.
    private var lastSpeechEnd = 0
    private var currentSize = 0
    private var currentHasSpeech = false
    private var nextChunkId = 0L
    private var nextSample = 0L
    private var finished = false
    private var refusedFinalSeals = 0
    private var discarded = false
    private var liveFeedActive = false
    private var nextLiveFeedToken = 0L
    private var activeLiveFeedToken: Long? = null
    private var sealedLiveChunkId: Long? = null
    private var sealedLiveFeedToken: Long? = null
    private var pendingLiveChunkId: Long? = null
    private var sealedLiveRequest: ConversationDictationAudioRequest? = null
    val requests = ConversationDictationAudioRequestLedger(this)

    var bufferedBytes: Int = 0
        internal set(value) {
            memory.release(heldBytes = field, remainingBytes = value)
            field = value
        }

    val hasSealedAudio: Boolean @Synchronized get() = queued.isNotEmpty() || inFlight.isNotEmpty()
    val hasPending: Boolean @Synchronized get() = currentSize > 0 || hasSealedAudio || heldPieces.isNotEmpty()

    init {
        require(chunkBytes > 0 && chunkBytes % 2 == 0)
        require(rotationLookaheadBytes <= chunkBytes / 2)
        require(requestBytes >= chunkBytes && requestBytes % 2 == 0)
        require(maxBufferedBytes >= chunkBytes && maxBufferedBytes % 2 == 0)
        require(minimumTailBytes in 0..chunkBytes && minimumTailBytes % 2 == 0)
    }

    /**
     * Appends one complete PCM16 read, or rejects all of it when the bounded backlog is full.
     *
     * Throws [OutOfMemoryError] when a full segment cannot be copied. The audio stored up to there then stays usable.
     */
    @Synchronized
    fun append(
        source: ByteArray,
        length: Int,
        hasSpeech: Boolean,
    ): Boolean {
        require(length in 0..source.size)
        require(length % 2 == 0)
        val requested = bufferedBytes + length
        // A read that completes a segment also copies it. Without a lookahead a pause right after any read does so too.
        val completesSegment = currentSize + length >= rotationAt + rotationLookaheadBytes
        val mayCopy = completesSegment || rotationLookaheadBytes == 0
        val copyBytes = if (mayCopy) minOf(currentSize + length, rotationAt) else 0
        val fits = !finished && requested <= maxBufferedBytes && memory.reserve(bufferedBytes, requested, copyBytes)
        if (!fits) return false
        var sourceOffset = 0
        try {
            while (sourceOffset < length) {
                val copied = minOf(length - sourceOffset, rotationAt + rotationLookaheadBytes - currentSize)
                source.copyInto(current, currentSize, sourceOffset, sourceOffset + copied)
                if (currentSize < rotationAt && hasSpeech) currentHasSpeech = true
                currentSize += copied
                sourceOffset += copied
                if (hasSpeech) lastSpeechEnd = currentSize
                if (currentSize == rotationAt + rotationLookaheadBytes) sealCurrent(rotationAt)
            }
        } finally {
            bufferedBytes += sourceOffset
            // Only a failed copy stores less than was reserved.
            memory.release(heldBytes = requested, remainingBytes = bufferedBytes)
        }
        notifyBuffer()
        return true
    }

    /** Seals the final short chunk. Repeated finish requests do not duplicate it. */
    @Synchronized
    fun finish() {
        if (finished) return
        finished = true
        sealFinalAudio()
        notifyBuffer()
    }

    /**
     * Without memory for the copy, the audio stays where it was recorded and the feeder's next read tries again.
     * Throws [OutOfMemoryError] once a feeder that has nothing else to send was refused too often.
     */
    private fun sealFinalAudio() {
        try {
            coalesceFinalTail()
            if (currentSize > 0) sealCurrent()
            refusedFinalSeals = 0
        } catch (refused: OutOfMemoryError) {
            if (refusedFinalSeals++ == 0) {
                conversationDictationDiagnostic("event=caller_audio_seal_failed bytes=$currentSize action=retain")
            }
            if (refusedFinalSeals > MAX_REFUSED_FINAL_SEALS && queued.isEmpty()) {
                refusedFinalSeals = 0
                throw refused
            }
        }
    }

    /**
     * Seals an utterance boundary once enough PCM exists to avoid rapid tiny provider requests.
     *
     * Throws [OutOfMemoryError] when the copy has no memory; the audio then stays where it was recorded.
     */
    @Synchronized
    fun sealCurrentIfAtLeast(minimumBytes: Int): Boolean {
        require(minimumBytes > 0 && minimumBytes % 2 == 0)
        if (finished || currentSize < minimumBytes || currentSize >= rotationAt) return false
        // A live request cannot be extended after EOF. Keep the next second on this side
        // of the pipe until we know it can stand alone, or finish flushes it with the prefix.
        if (rotationLookaheadBytes == 0) {
            sealCurrent()
        } else {
            rotationAt = currentSize
        }
        return true
    }

    /** Claims the unsealed capture buffer for incremental live streaming when no sealed chunk is ahead of it. */
    @Synchronized
    @Suppress("ComplexCondition")
    fun claimLiveFeed(): ConversationDictationLiveFeedHandle? {
        if (
            discarded ||
            finished ||
            liveFeedActive ||
            inFlight.isNotEmpty() ||
            queued.isNotEmpty() ||
            currentSize == 0
        ) {
            return null
        }
        val chunkId = pendingLiveChunkId ?: (++nextChunkId).also { pendingLiveChunkId = it }
        val token = ++nextLiveFeedToken
        // The claim counts only once everything it needs exists. A full heap would otherwise lock the audio away.
        val handle = memory.describe(ConversationDictationLiveFeedHandle(chunkId, token, firstSample = nextSample))
        activeLiveFeedToken = token
        liveFeedActive = true
        return handle
    }

    /** Reads newly captured bytes for an owned live-feed claim, or returns its sealed final request and tail. */
    @Synchronized
    @Suppress("ReturnCount", "ComplexCondition")
    fun readLiveSlice(
        chunkId: Long,
        feedToken: Long,
        fromOffset: Int,
        timeoutMillis: Long,
        keepWaiting: () -> Boolean,
    ): ConversationDictationLiveFeedSlice? {
        if (!keepWaiting()) return null
        val sealed =
            sealedLiveRequest?.takeIf {
                sealedLiveFeedToken == feedToken && it.chunk.chunkId == chunkId
            }
        if (sealed != null) {
            // Retain sealedLiveChunkId and sealedLiveFeedToken until the stream adopts ownership or settles.
            val pcm = sealed.chunk.pcm
            val remaining = memory.allocate((pcm.size - fromOffset).coerceAtLeast(0))
            if (remaining.isNotEmpty()) pcm.copyInto(remaining, startIndex = fromOffset)
            sealedLiveRequest = null
            return ConversationDictationLiveFeedSlice.Sealed(sealed, remaining)
        }
        if (discarded || !liveFeedActive || activeLiveFeedToken != feedToken || pendingLiveChunkId != chunkId) {
            return ConversationDictationLiveFeedSlice.Cancelled
        }
        val available = minOf(currentSize, rotationAt)
        if (available > fromOffset) {
            return ConversationDictationLiveFeedSlice.Available(
                pcm = current.copyInto(memory.allocate(available - fromOffset), 0, fromOffset, available),
                nextOffset = available,
            )
        }
        // No later read or pause closes a finished recording, so a refused final copy is repeated here.
        if (finished) sealFinalAudio()
        if (liveFeedActive) waitBuffer(timeoutMillis)
        return null
    }

    /** Transfers sealed live-feed ownership to the stream after it adopts the chunk under its claim lock. */
    @Synchronized
    fun adoptSealedLiveFeed(
        chunkId: Long,
        feedToken: Long,
    ) {
        if (sealedLiveFeedToken == feedToken) clearSealedLiveOwnership(chunkId)
    }

    /** Clears live-feed ownership tracking once [chunkId] settles via retry or acknowledgement. */
    @Synchronized
    internal fun clearSealedLiveOwnership(chunkId: Long) {
        if (sealedLiveChunkId == chunkId) {
            sealedLiveChunkId = null
            sealedLiveFeedToken = null
            sealedLiveRequest = null
        }
    }

    /** Releases only the matching live-feed claim, preserving unsealed PCM or requeuing its sealed chunk. */
    @Synchronized
    fun releaseLiveFeed(
        chunkId: Long,
        feedToken: Long,
        requeue: Boolean,
    ): Boolean {
        val changed =
            when {
                liveFeedActive && activeLiveFeedToken == feedToken && pendingLiveChunkId == chunkId -> {
                    liveFeedActive = false
                    activeLiveFeedToken = null
                    true
                }
                sealedLiveChunkId == chunkId && sealedLiveFeedToken == feedToken && inFlight.containsKey(chunkId) -> {
                    clearSealedLiveOwnership(chunkId)
                    if (requeue) retry(chunkId) else acknowledge(chunkId)
                }
                else -> false
            }
        notifyBuffer()
        return changed
    }

    /** Waits briefly for captured PCM, a seal event, or a feeder wakeup. */
    @Synchronized
    fun waitForAudio(timeoutMillis: Long) {
        if (!discarded) waitBuffer(timeoutMillis)
    }

    /** Wakes any feeder waiting for provider readiness, audio arrival, or cancellation. */
    @Synchronized
    fun wakeFeeders() = notifyBuffer()

    /**
     * Holds the newest boundary until a useful successor exists or capture finishes. A caller that
     * declares trailing context also waits until that much following audio exists.
     */
    @Synchronized
    fun poll(followingBytes: Int = 0): ConversationDictationAudioChunk? = peekNext(followingBytes)?.also(::claimNext)

    /** What [poll] would hand out, not yet claimed. The last chunk waits for a refused short end. Requires the lock. */
    internal fun peekNext(followingBytes: Int): ConversationDictationAudioChunk? {
        val boundaryHeld = !finished && queued.size == 1 && currentSize < minimumTailBytes
        val contextHeld =
            !finished &&
                followingBytes > 0 &&
                queued.isNotEmpty() &&
                currentSize + queued.sumOf { it.pcm.size } - queued.first.pcm.size < followingBytes
        val held = boundaryHeld || contextHeld
        if (inFlight.isNotEmpty() || liveFeedActive || held) return null
        if (finished) sealFinalAudio()
        val endWaits = refusedFinalSeals in 1..MAX_REFUSED_FINAL_SEALS && currentSize < minimumTailBytes
        return queued.peekFirst()?.takeUnless { endWaits && queued.size == 1 }
    }

    /** Hands out [chunk], the first in the queue. Requires the buffer's lock. */
    internal fun claimNext(chunk: ConversationDictationAudioChunk) {
        inFlight[chunk.chunkId] = chunk
        queued.removeFirst()
    }

    /**
     * Copies up to [length] bytes captured contiguously after [chunk], zero-filled at the end. Read
     * only: the copied audio stays queued as the next request's own input.
     */
    @Synchronized
    fun copyFollowing(
        chunk: ConversationDictationAudioChunk,
        length: Int,
    ): ByteArray {
        val copy = ByteArray(length)
        var copied = 0
        var expected = chunk.lastSampleExclusive
        for (next in queued) {
            if (copied == length || next.firstSample != expected) return copy
            val take = minOf(length - copied, next.pcm.size)
            next.pcm.copyInto(copy, destinationOffset = copied, endIndex = take)
            copied += take
            expected = next.lastSampleExclusive
        }
        if (copied < length && nextSample == expected) {
            current.copyInto(copy, destinationOffset = copied, endIndex = minOf(length - copied, currentSize))
        }
        return copy
    }

    /** A final chunk is proven only after capture seals and no later PCM can extend its input. */
    @Synchronized
    fun isFinalChunk(chunkId: Long): Boolean =
        finished &&
            currentSize == 0 &&
            queued.isEmpty() &&
            inFlight.size == 1 &&
            inFlight.containsKey(chunkId)

    /** Lets later pieces run without releasing the PCM of a voiced piece awaiting transcript alignment. */
    @Synchronized
    fun deferPiece(chunkId: Long): Boolean {
        val chunk = inFlight[chunkId] ?: return false
        heldPieces.add(chunk)
        inFlight.remove(chunkId)
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId)
        notifyBuffer()
        return true
    }

    /** Releases a covered piece, or returns the original chunk to Retry when coverage is uncertain. */
    @Synchronized
    fun settleDeferredPiece(
        chunkId: Long,
        covered: Boolean,
    ): Boolean {
        val index = heldPieces.indexOfFirst { it.chunkId == chunkId }
        if (index < 0) return false
        val chunk = heldPieces[index]
        if (covered) {
            bufferedBytes -= chunk.pcm.size
            chunk.pcm.fill(0)
        } else {
            queued.addFirst(chunk)
        }
        heldPieces.removeAt(index)
        notifyBuffer()
        return true
    }

    /** Returns a failed in-flight chunk to the front without changing byte accounting or identity. */
    @Synchronized
    fun retry(chunkId: Long): Boolean {
        val chunk = inFlight.remove(chunkId) ?: return false
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId, preserveReplay = true)
        queued.addFirst(chunk)
        notifyBuffer()
        return true
    }

    /**
     * Requeues one rejected chunk after extending it with contiguous audio captured after it.
     *
     * Some providers classify a short speech-bearing chunk as no-speech. Retrying the identical
     * bytes can then block every later chunk. Coalescing preserves sample order and byte accounting
     * while giving the provider more context, up to the normal maximum chunk size. A full heap ends the
     * extension early, and the chunk goes back with what it has.
     */
    @Synchronized
    fun retryWithFollowingAudio(chunkId: Long): Boolean {
        val original = inFlight.remove(chunkId) ?: return false
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId, rejectReplay = true)
        // Keep recording into a live successor. Forcing it closed here can strand the
        // next microphone read in a separate request just as the user presses Send.
        var merged = original
        val refused =
            try {
                if (currentSize > 0 && !finished && rotationLookaheadBytes == 0) sealCurrent()
                while (true) {
                    merged = mergeNextQueued(merged) ?: break
                }
                merged = extendFromLiveAudio(merged)
                false
            } catch (_: OutOfMemoryError) {
                true
            }
        queued.addFirst(merged)
        notifyBuffer()
        if (refused) {
            conversationDictationDiagnostic("event=caller_audio_seal_failed bytes=${merged.pcm.size} action=retain")
        }
        return true
    }

    /** Moves audio of the next queued chunk to the end of [chunk]. Returns null when none follows or fits. */
    @Suppress("ReturnCount")
    private fun mergeNextQueued(chunk: ConversationDictationAudioChunk): ConversationDictationAudioChunk? {
        val following = queued.firstOrNull() ?: return null
        val consumedBytes = retryPrefixBytes(chunkBytes - chunk.pcm.size, following.pcm.size)
        if (following.firstSample != chunk.lastSampleExclusive || consumedBytes == 0) return null
        // Nothing may change before both replacements are complete, or a full heap would lose the audio.
        val combined = memory.allocate(chunk.pcm.size + consumedBytes)
        val rest = memory.allocate(following.pcm.size - consumedBytes)
        chunk.pcm.copyInto(combined)
        following.pcm.copyInto(combined, destinationOffset = chunk.pcm.size, endIndex = consumedBytes)
        following.pcm.copyInto(rest, startIndex = consumedBytes)
        val boundary = following.firstSample + consumedBytes / 2L
        val hasSpeech = chunk.hasSpeech || following.hasSpeech
        val remainder = memory.describe(following.copy(firstSample = boundary, pcm = rest))
        val merged =
            memory.describe(chunk.copy(lastSampleExclusive = boundary, hasSpeech = hasSpeech, pcm = combined))
        queued.removeFirst()
        if (rest.isNotEmpty()) queued.addFirst(remainder)
        chunk.pcm.fill(0)
        following.pcm.fill(0)
        return merged
    }

    /**
     * Returns an in-flight chunk to the front as smaller chunks over the same samples, or changes nothing. A replay
     * anchor rules this out, because a split would separate an earlier span from its audio.
     */
    @Synchronized
    fun retryInPieces(chunkId: Long): ConversationDictationPauseEvidence? {
        val chunk = inFlight[chunkId]?.takeUnless { retainAnchor } ?: return null
        val split = chunk.splitIntoPieces(memory) { ++nextChunkId } ?: return null
        inFlight.remove(chunkId)
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId)
        split.pieces.asReversed().forEach(queued::addFirst)
        chunk.pcm.fill(0)
        notifyBuffer()
        return split.pauseEvidence
    }

    /** Borrow only contiguous, unclaimed PCM and keep a decodable successor even if Send follows immediately. */
    private fun extendFromLiveAudio(chunk: ConversationDictationAudioChunk): ConversationDictationAudioChunk {
        val available = currentSize - rotationLookaheadBytes
        val take = minOf(chunkBytes - chunk.pcm.size, available)
        if (take <= 0 || queued.isNotEmpty() || chunk.lastSampleExclusive != nextSample) return chunk

        val pcm = chunk.pcm.copyInto(memory.allocate(chunk.pcm.size + take))
        current.copyInto(pcm, destinationOffset = chunk.pcm.size, endIndex = take)
        val extended =
            memory.describe(
                chunk.copy(
                    lastSampleExclusive = nextSample + take / 2L,
                    hasSpeech = chunk.hasSpeech || currentHasSpeech,
                    pcm = pcm,
                ),
            )
        chunk.pcm.fill(0)
        consumeCurrentPrefix(take)
        return extended
    }

    /** A partial retry must leave enough audio for the next standalone live request. */
    private fun retryPrefixBytes(
        capacity: Int,
        available: Int,
    ): Int =
        if (available <= capacity) {
            available
        } else {
            minOf(capacity, (available - rotationLookaheadBytes).coerceAtLeast(0))
        }

    /** Clears volatile audio after cancellation or an unrecoverable provider failure. */
    @Synchronized
    fun discard() {
        requests.forgetRecognized()
        queued.forEach { it.pcm.fill(0) }
        inFlight.values.forEach { it.pcm.fill(0) }
        heldPieces.forEach { it.pcm.fill(0) }
        heldPieces.clear()
        current.fill(0)
        queued.clear()
        inFlight.clear()
        currentSize = 0
        currentHasSpeech = false
        lastSpeechEnd = 0
        bufferedBytes = 0
        finished = true
        discarded = true
        liveFeedActive = false
        activeLiveFeedToken = null
        sealedLiveChunkId = null
        sealedLiveFeedToken = null
        pendingLiveChunkId = null
        sealedLiveRequest = null
        notifyBuffer()
    }

    /**
     * A stop just after a sentence boundary must not send a context-free subsecond request.
     * The last unclaimed chunk is still ours: merge its short tail, or rebalance a full chunk
     * into two bounded requests. No samples are discarded, replayed or classified as silence.
     */
    private fun coalesceFinalTail() {
        val needsTailCoalesce = currentSize in 1 until minimumTailBytes && queued.isNotEmpty()
        if (liveFeedActive || !needsTailCoalesce) return
        val previous = queued.last()
        val combined = memory.allocate(previous.pcm.size + currentSize)
        previous.pcm.copyInto(combined)
        current.copyInto(combined, destinationOffset = previous.pcm.size, endIndex = currentSize)
        val hasSpeech = previous.hasSpeech || currentHasSpeech
        val prefixBytes = if (combined.size <= chunkBytes) combined.size else combined.size - minimumTailBytes
        val merged =
            memory.describe(
                previous.copy(
                    lastSampleExclusive = previous.firstSample + prefixBytes / 2L,
                    hasSpeech = hasSpeech,
                    pcm = combined.copyInto(memory.allocate(prefixBytes), endIndex = prefixBytes),
                ),
            )
        // Nothing may change before both copies exist, or a full heap would lose the previous chunk.
        queued.removeLast()
        queued.addLast(merged)
        nextSample = previous.firstSample + prefixBytes / 2L
        current.fill(0)
        currentSize = combined.size - prefixBytes
        combined.copyInto(current, startIndex = prefixBytes)
        // Conservatively retain speech evidence after rebalancing; never infer silence from duration.
        currentHasSpeech = currentSize > 0 && hasSpeech
        previous.pcm.fill(0)
        combined.fill(0)
    }

    /** Copies the partial buffer into an immutable chunk and advances its non-overlapping sample range. */
    @Synchronized
    private fun sealCurrent(prefixBytes: Int = currentSize) {
        val pcm = current.copyInto(memory.allocate(prefixBytes), endIndex = prefixBytes)
        val firstSample = nextSample
        val sampleCount = pcm.size / 2L
        val chunkId = pendingLiveChunkId ?: ++nextChunkId
        val chunk =
            memory.describe(
                ConversationDictationAudioChunk(
                    sessionId = sessionId,
                    chunkId = chunkId,
                    firstSample = firstSample,
                    lastSampleExclusive = firstSample + sampleCount,
                    hasSpeech = currentHasSpeech || (prefixBytes == currentSize && lastSpeechEnd > 0),
                    pcm = pcm,
                ),
            )
        val liveRequest = if (liveFeedActive) requests.attachLiveChunk(chunk) else null
        if (liveRequest != null) {
            inFlight[chunk.chunkId] = chunk
            liveFeedActive = false
            sealedLiveChunkId = chunk.chunkId
            sealedLiveFeedToken = activeLiveFeedToken
            activeLiveFeedToken = null
            sealedLiveRequest = liveRequest
        } else {
            queued.addLast(chunk)
        }
        pendingLiveChunkId = null
        consumeCurrentPrefix(prefixBytes)
        notifyBuffer()
    }

    /** Advance only the consumed samples. The remainder still belongs to the active recording. */
    private fun consumeCurrentPrefix(prefixBytes: Int) {
        nextSample += prefixBytes / 2L
        val remaining = currentSize - prefixBytes
        if (remaining > 0) current.copyInto(current, startIndex = prefixBytes, endIndex = currentSize)
        current.fill(0, remaining, currentSize)
        currentSize = remaining
        lastSpeechEnd = (lastSpeechEnd - prefixBytes).coerceIn(0, remaining)
        currentHasSpeech = lastSpeechEnd > 0
        rotationAt = chunkBytes - rotationLookaheadBytes
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    /** Wakes any live-feed reader blocked waiting for fresh PCM samples or seal/close transitions. */
    private fun notifyBuffer() = (this as Object).notifyAll()

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    /** Waits up to [timeoutMillis] for live PCM arrival or a buffer state change. */
    private fun waitBuffer(timeoutMillis: Long) = (this as Object).wait(timeoutMillis)
}
