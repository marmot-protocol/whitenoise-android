package dev.ipf.whitenoise.android.audio.tts

/** Flattened queue indexes rebuilt whenever the message window changes, with lazily cached message weights. */
internal data class TtsQueueProjection(
    val chunks: List<TtsChunk>,
    val messageFirstChunkIndex: List<Int>,
    val messageSentenceCount: List<Int>,
) {
    private val chunkOffsetsInMessage = IntArray(chunks.size)
    private val messageSpeakableLengths = IntArray(messageFirstChunkIndex.size)
    private val cachedWeightedLengths = IntArray(messageFirstChunkIndex.size) { UNCOMPUTED_WEIGHTED_LENGTH }

    init {
        for (messageIndex in messageFirstChunkIndex.indices) {
            val first = messageFirstChunkIndex[messageIndex]
            val endExclusive = messageFirstChunkIndex.getOrNull(messageIndex + 1) ?: chunks.size
            var offset = 0
            for (chunkIndex in first until endExclusive) {
                chunkOffsetsInMessage[chunkIndex] = offset
                offset += chunks[chunkIndex].text.length
            }
            messageSpeakableLengths[messageIndex] = offset
        }
    }

    fun messageIndexForChunk(chunkIndex: Int): Int {
        // Binary search over sorted first-chunk offsets avoids quadratic
        // reflattens as the paged window grows.
        var low = 0
        var high = messageFirstChunkIndex.size - 1
        var messageIndex = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (messageFirstChunkIndex[mid] <= chunkIndex) {
                messageIndex = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return messageIndex
    }

    fun firstChunkIndexOfMessage(messageIndex: Int): Int = messageFirstChunkIndex[messageIndex]

    /** Precomputed UTF-16 character offset of [chunkIndex] within its owning message. */
    fun chunkOffsetInMessage(chunkIndex: Int): Int = chunkOffsetsInMessage[chunkIndex]

    /** Precomputed total UTF-16 speakable character length of [messageIndex]. */
    fun messageSpeakableLength(messageIndex: Int): Int = messageSpeakableLengths[messageIndex]

    /** Lazily computes and caches spoken weight units for [messageIndex] so ETA polls stay O(1). */
    fun messageWeightedLength(messageIndex: Int): Int {
        if (messageIndex !in cachedWeightedLengths.indices) return 0
        var total = cachedWeightedLengths[messageIndex]
        if (total == UNCOMPUTED_WEIGHTED_LENGTH) {
            val first = firstChunkIndexOfMessage(messageIndex)
            val endExclusive = messageFirstChunkIndex.getOrNull(messageIndex + 1) ?: chunks.size
            total = 0
            for (index in first until endExclusive) {
                total += TtsWordTimingEstimate.weightedLengthOf(chunks[index].text)
            }
            cachedWeightedLengths[messageIndex] = total
        }
        return total
    }

    fun firstChunkIndexOfSentence(
        messageIndex: Int,
        sentenceIndex: Int,
    ): Int? {
        val first = firstChunkIndexOfMessage(messageIndex)
        val endExclusive =
            messageFirstChunkIndex.getOrNull(messageIndex + 1) ?: chunks.size
        return (first until endExclusive).firstOrNull { chunks[it].sentenceIndex == sentenceIndex }
    }

    fun firstChunkIndexOfSentenceContaining(chunkIndex: Int): Int {
        var index = chunkIndex
        while (index > 0 && inSameSentence(index - 1, chunkIndex)) index--
        return index
    }

    fun firstChunkIndexAfterSentenceContaining(chunkIndex: Int): Int {
        var index = chunkIndex + 1
        while (index < chunks.size && inSameSentence(index, chunkIndex)) index++
        return index
    }

    private fun inSameSentence(
        first: Int,
        second: Int,
    ): Boolean =
        messageIndexForChunk(first) == messageIndexForChunk(second) &&
            chunks[first].sentenceIndex == chunks[second].sentenceIndex

    companion object {
        private const val UNCOMPUTED_WEIGHTED_LENGTH = -1
        val EMPTY = TtsQueueProjection(emptyList(), emptyList(), emptyList())

        fun from(messages: List<TtsQueuedMessage>): TtsQueueProjection {
            val firstIndices = ArrayList<Int>(messages.size)
            val sentenceCounts = ArrayList<Int>(messages.size)
            val flat = ArrayList<TtsChunk>(messages.sumOf { it.chunks.size })
            var nextIndex = 0
            for (message in messages) {
                // Empty messages duplicate first-chunk indices and alias targets.
                require(message.chunks.isNotEmpty()) { "queued messages must contain at least one chunk" }
                firstIndices += nextIndex
                sentenceCounts += (message.chunks.maxOfOrNull(TtsChunk::sentenceIndex) ?: -1) + 1
                for (chunk in message.chunks) {
                    flat +=
                        chunk.copy(
                            index = nextIndex,
                            messageIdHex = message.messageIdHex,
                            projectionId = message.projectionId,
                            timelineAt = message.timelineAt,
                        )
                    nextIndex += 1
                }
            }
            return TtsQueueProjection(flat, firstIndices, sentenceCounts)
        }
    }
}
