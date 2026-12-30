package dev.ipf.whitenoise.android.audio

import java.util.ArrayDeque

private const val DEFAULT_DICTATION_CHUNK_BYTES = 480_000
private const val DEFAULT_DICTATION_REQUEST_BYTES = 960_000

/** One immutable, non-overlapping caller-audio segment owned by a logical dictation session. */
internal data class ConversationDictationAudioChunk(
    val sessionId: Long,
    val chunkId: Long,
    val firstSample: Long,
    val lastSampleExclusive: Long,
    val hasSpeech: Boolean,
    val pcm: ByteArray,
)

/** A provider request distinguishes newly owned samples from previously recognized context. */
internal data class ConversationDictationAudioRequest(
    val chunk: ConversationDictationAudioChunk,
    val replayParts: List<ConversationDictationAudioChunk> = emptyList(),
    val replacedSpanId: Long? = null,
) {
    val pcmParts: List<ConversationDictationAudioChunk> get() = replayParts + chunk
    val version: String get() = "${chunk.chunkId}:${chunk.pcm.size}:${replacedSpanId ?: 0L}"
}

/** The only transcript edit permitted by an acknowledged, fully supplied request. */
internal data class ConversationDictationAudioSettlement(
    val spanId: Long,
    val replacedSpanId: Long?,
    val transcript: String,
)

/** Active handle for streaming unsealed PCM directly from the capture buffer. */
internal data class ConversationDictationLiveFeedHandle(
    val chunkId: Long,
    val feedToken: Long,
    val firstSample: Long,
)

/** Next incremental read from an active live-streamed capture segment. */
internal sealed interface ConversationDictationLiveFeedSlice {
    data class Available(
        val pcm: ByteArray,
        val nextOffset: Int,
    ) : ConversationDictationLiveFeedSlice

    data class Sealed(
        val request: ConversationDictationAudioRequest,
        val remainingPcm: ByteArray,
    ) : ConversationDictationLiveFeedSlice

    data object Cancelled : ConversationDictationLiveFeedSlice
}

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
    private val queued = ArrayDeque<ConversationDictationAudioChunk>()
    internal val inFlight = mutableMapOf<Long, ConversationDictationAudioChunk>()
    private val current = ByteArray(chunkBytes)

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

    val hasPending: Boolean
        @Synchronized get() = currentSize > 0 || queued.isNotEmpty() || inFlight.isNotEmpty()

    init {
        require(chunkBytes > 0 && chunkBytes % 2 == 0)
        require(rotationLookaheadBytes <= chunkBytes / 2)
        require(requestBytes >= chunkBytes && requestBytes % 2 == 0)
        require(maxBufferedBytes >= chunkBytes && maxBufferedBytes % 2 == 0)
        require(minimumTailBytes in 0..chunkBytes && minimumTailBytes % 2 == 0)
    }

    /** Appends one complete PCM16 read, or rejects all of it when the bounded backlog is full. */
    @Synchronized
    fun append(
        source: ByteArray,
        length: Int,
        hasSpeech: Boolean,
    ): Boolean {
        require(length in 0..source.size)
        require(length % 2 == 0)
        val requested = bufferedBytes + length
        // A read that completes a segment also copies it.
        val copyBytes = if (currentSize + length >= rotationAt + rotationLookaheadBytes) rotationAt else 0
        val fits = !finished && requested <= maxBufferedBytes && memory.reserve(bufferedBytes, requested, copyBytes)
        if (!fits) return false
        var sourceOffset = 0
        while (sourceOffset < length) {
            val copied = minOf(length - sourceOffset, rotationAt + rotationLookaheadBytes - currentSize)
            source.copyInto(current, currentSize, sourceOffset, sourceOffset + copied)
            if (currentSize < rotationAt && hasSpeech) currentHasSpeech = true
            currentSize += copied
            sourceOffset += copied
            if (hasSpeech) lastSpeechEnd = currentSize
            if (currentSize == rotationAt + rotationLookaheadBytes) sealCurrent(rotationAt)
        }
        bufferedBytes += length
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

    /** Without memory for the copy, the audio stays where it was recorded and the next [poll] tries again. */
    private fun sealFinalAudio() {
        try {
            coalesceFinalTail()
            if (currentSize > 0) sealCurrent()
        } catch (_: OutOfMemoryError) {
            conversationDictationDiagnostic("event=caller_audio_seal_failed bytes=$currentSize action=retain")
        }
    }

    /** Seals an utterance boundary once enough PCM exists to avoid rapid tiny provider requests. */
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
        liveFeedActive = true
        activeLiveFeedToken = token
        return ConversationDictationLiveFeedHandle(chunkId = chunkId, feedToken = token, firstSample = nextSample)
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
            sealedLiveRequest = null
            // Retain sealedLiveChunkId and sealedLiveFeedToken until the stream adopts ownership or settles.
            val pcm = sealed.chunk.pcm
            val remaining = if (fromOffset < pcm.size) pcm.copyOfRange(fromOffset, pcm.size) else ByteArray(0)
            return ConversationDictationLiveFeedSlice.Sealed(sealed, remaining)
        }
        if (discarded || !liveFeedActive || activeLiveFeedToken != feedToken || pendingLiveChunkId != chunkId) {
            return ConversationDictationLiveFeedSlice.Cancelled
        }
        val available = minOf(currentSize, rotationAt)
        if (available > fromOffset) {
            return ConversationDictationLiveFeedSlice.Available(
                pcm = current.copyOfRange(fromOffset, available),
                nextOffset = available,
            )
        }
        waitBuffer(timeoutMillis)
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
    fun poll(followingBytes: Int = 0): ConversationDictationAudioChunk? {
        val boundaryHeld = !finished && queued.size == 1 && currentSize < minimumTailBytes
        val contextHeld =
            !finished &&
                followingBytes > 0 &&
                queued.isNotEmpty() &&
                currentSize + queued.sumOf { it.pcm.size } - queued.first.pcm.size < followingBytes
        val held = boundaryHeld || contextHeld
        if (inFlight.isNotEmpty() || liveFeedActive || held) return null
        if (finished) sealFinalAudio()
        return queued.pollFirst()?.also { chunk -> inFlight[chunk.chunkId] = chunk }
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
     * while giving the provider more context, up to the normal maximum chunk size.
     */
    @Synchronized
    fun retryWithFollowingAudio(chunkId: Long): Boolean {
        val original = inFlight.remove(chunkId) ?: return false
        clearSealedLiveOwnership(chunkId)
        requests.cancelContext(chunkId)
        // Keep recording into a live successor. Forcing it closed here can strand the
        // next microphone read in a separate request just as the user presses Send.
        if (currentSize > 0 && !finished && rotationLookaheadBytes == 0) sealCurrent()
        var merged = original
        while (merged.pcm.size < chunkBytes && queued.isNotEmpty()) {
            val following = queued.first
            val consumedBytes = retryPrefixBytes(chunkBytes - merged.pcm.size, following.pcm.size)
            if (following.firstSample != merged.lastSampleExclusive || consumedBytes == 0) break
            queued.removeFirst()
            val combined = ByteArray(merged.pcm.size + consumedBytes)
            merged.pcm.copyInto(combined)
            following.pcm.copyInto(combined, destinationOffset = merged.pcm.size, endIndex = consumedBytes)
            merged.pcm.fill(0)
            merged =
                merged.copy(
                    lastSampleExclusive = merged.lastSampleExclusive + consumedBytes / 2L,
                    hasSpeech = merged.hasSpeech || following.hasSpeech,
                    pcm = combined,
                )
            if (consumedBytes < following.pcm.size) {
                queued.addFirst(
                    following.copy(
                        firstSample = following.firstSample + consumedBytes / 2L,
                        pcm = following.pcm.copyOfRange(consumedBytes, following.pcm.size),
                    ),
                )
            }
            following.pcm.fill(0)
        }
        queued.addFirst(extendFromLiveAudio(merged))
        notifyBuffer()
        return true
    }

    /** Borrow only contiguous, unclaimed PCM and keep a decodable successor even if Send follows immediately. */
    private fun extendFromLiveAudio(chunk: ConversationDictationAudioChunk): ConversationDictationAudioChunk {
        val available = currentSize - rotationLookaheadBytes
        val take = minOf(chunkBytes - chunk.pcm.size, available)
        if (take <= 0 || queued.isNotEmpty() || chunk.lastSampleExclusive != nextSample) return chunk

        val pcm = chunk.pcm.copyOf(chunk.pcm.size + take)
        current.copyInto(pcm, destinationOffset = chunk.pcm.size, endIndex = take)
        chunk.pcm.fill(0)
        val hasSpeech = chunk.hasSpeech || currentHasSpeech
        consumeCurrentPrefix(take)
        return chunk.copy(lastSampleExclusive = nextSample, hasSpeech = hasSpeech, pcm = pcm)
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
            previous.copy(
                lastSampleExclusive = previous.firstSample + prefixBytes / 2L,
                hasSpeech = hasSpeech,
                pcm = combined.copyInto(memory.allocate(prefixBytes), endIndex = prefixBytes),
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
        pendingLiveChunkId = null
        val chunk =
            ConversationDictationAudioChunk(
                sessionId = sessionId,
                chunkId = chunkId,
                firstSample = firstSample,
                lastSampleExclusive = firstSample + sampleCount,
                hasSpeech = currentHasSpeech || (prefixBytes == currentSize && lastSpeechEnd > 0),
                pcm = pcm,
            )
        if (liveFeedActive) {
            liveFeedActive = false
            sealedLiveChunkId = chunk.chunkId
            sealedLiveFeedToken = activeLiveFeedToken
            activeLiveFeedToken = null
            inFlight[chunk.chunkId] = chunk
            sealedLiveRequest = requests.attachLiveChunk(chunk)
        } else {
            queued.addLast(chunk)
        }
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
