package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.state.runCatchingException
import kotlinx.coroutines.withTimeoutOrNull
import java.text.BreakIterator
import java.util.Locale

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
        val message = messageIndexForChunk(chunkIndex)
        val sentence = chunks[chunkIndex].sentenceIndex
        var index = chunkIndex
        while (index > 0 && messageIndexForChunk(index - 1) == message && chunks[index - 1].sentenceIndex == sentence) {
            index--
        }
        return index
    }

    fun firstChunkIndexAfterSentenceContaining(chunkIndex: Int): Int {
        val message = messageIndexForChunk(chunkIndex)
        val sentence = chunks[chunkIndex].sentenceIndex
        var index = chunkIndex + 1
        while (index < chunks.size &&
            messageIndexForChunk(index) == message &&
            chunks[index].sentenceIndex == sentence
        ) {
            index++
        }
        return index
    }

    /** Extends this projection with [moreMessages] without copying existing chunks or discarding cached weights. */
    fun append(moreMessages: List<TtsQueuedMessage>): TtsQueueProjection {
        if (moreMessages.isEmpty()) return this
        val addedChunks = moreMessages.sumOf { it.chunks.size }
        val flat = ArrayList<TtsChunk>(chunks.size + addedChunks).apply { addAll(chunks) }
        val firstIndices =
            ArrayList<Int>(messageFirstChunkIndex.size + moreMessages.size).apply {
                addAll(messageFirstChunkIndex)
            }
        val sentenceCounts =
            ArrayList<Int>(messageSentenceCount.size + moreMessages.size).apply {
                addAll(messageSentenceCount)
            }
        var nextIndex = chunks.size
        for (message in moreMessages) {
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
        return TtsQueueProjection(flat, firstIndices, sentenceCounts).also { next ->
            cachedWeightedLengths.copyInto(next.cachedWeightedLengths)
        }
    }

    companion object {
        private const val UNCOMPUTED_WEIGHTED_LENGTH = -1
        val EMPTY = TtsQueueProjection(emptyList(), emptyList(), emptyList())

        fun from(messages: List<TtsQueuedMessage>): TtsQueueProjection = EMPTY.append(messages)
    }
}

/** One navigable speakable message and its sentence chunks in the playback queue. */
internal data class TtsQueuedMessage(
    val senderKey: String,
    val senderDisplayName: String,
    val preview: String,
    val chunks: List<TtsChunk>,
    // Stable conversation identity, empty for ad-hoc speech. Window mutations
    // key their bookkeeping on this, never on flattened positions.
    val messageIdHex: String = "",
    /** Stable identity of the rendered projection addressed by chunk mappings. */
    val projectionId: String = "",
    // Timeline position of the source record, 0 for ad-hoc speech — edge
    // walks anchor recovery on it when the loaded window no longer holds
    // the anchor id.
    val timelineAt: ULong = 0uL,
    val announcementsPrepared: Boolean = false,
    val prepared: dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage? = null,
    /** Non-null marks a document entry, whose filename and sender are never prefixed to its spoken content. */
    val attachmentDisplayName: String? = null,
    /** The immutable projection submitted to speech, retained only by this bounded queue. */
    val presentationEntry: TtsSpeakableEntry? = null,
    /** Authoritative roster context carried with this request, independent of loaded message authors. */
    val conversationMemberCount: Int? = null,
)

internal class TtsSentenceSeekLoader(
    private val resolvePager: () -> TtsHistoryPager?,
    private val isCurrent: () -> Boolean,
) {
    suspend fun load(
        messageIdHex: String,
        timelineAt: ULong,
    ): TtsSpeakableEntry? =
        runCatchingException {
            withTimeoutOrNull(SEEK_TIMEOUT_MS) {
                resolvePager()?.let { find(it, messageIdHex, timelineAt) }
            }
        }.getOrNull()

    private suspend fun find(
        pager: TtsHistoryPager,
        messageIdHex: String,
        timelineAt: ULong,
    ): TtsSpeakableEntry? {
        var record = pager.timelineRecords().firstOrNull { it.messageIdHex == messageIdHex }
        var pages = 0
        while (record == null && pages < MAX_SEEK_PAGES && isCurrent()) {
            pages++
            if (!advance(pager, timelineAt)) break
            record = pager.timelineRecords().firstOrNull { it.messageIdHex == messageIdHex }
        }
        return if (record != null && isCurrent()) pager.projectSpeakable(record) else null
    }

    private suspend fun advance(
        pager: TtsHistoryPager,
        timelineAt: ULong,
    ): Boolean {
        val records = pager.timelineRecords()
        val oldest = records.firstOrNull()?.recordedAt
        val newest = records.lastOrNull()?.recordedAt
        return when {
            oldest != null && timelineAt < oldest && pager.hasMoreBefore -> pager.loadOlder()
            newest != null && timelineAt > newest && pager.hasMoreAfter -> pager.loadNewer()
            else -> false
        }
    }

    private companion object {
        const val SEEK_TIMEOUT_MS = 5_000L
        const val MAX_SEEK_PAGES = 6
    }
}

/**
 * One engine-safe piece of speakable text and its position in the final queue.
 * [sentenceIndex] identifies the logical sentence within its message: a long
 * sentence split into several engine-safe chunks keeps one shared index, so
 * navigation and progress count sentences, never raw chunks.
 *
 * [sourceStart] and [sourceEnd] are half-open UTF-16 offsets into the message's
 * projected speech text. The queue uses them to retain reversible visible-text
 * mappings through sentence and engine-length splitting.
 */
data class TtsChunk(
    val text: String,
    val index: Int,
    val sentenceIndex: Int = 0,
    val sourceStart: Int = 0,
    val sourceEnd: Int = text.length,
    /** Full projected speech text used to validate word and grapheme boundaries across hard splits. */
    val sourceText: String = text,
    val messageIdHex: String = "",
    val projectionId: String = "",
    val timelineAt: ULong = 0uL,
    // Offsets are relative to the exact [text] submitted to the engine.
    val visibleSpans: List<TtsSpokenTextSpan> = emptyList(),
    val senderPrefix: TtsTextRange? = null,
    val locale: Locale = Locale.getDefault(),
)

object TtsChunker {
    /** Logical sentences in [text], using the same boundaries as chunking. */
    internal fun sentences(
        text: String,
        locale: Locale,
    ): List<String> = logicalSentences(text, locale).map(TextSlice::text)

    /** Index of the logical sentence containing [offset] in UTF-16 code units. */
    internal fun sentenceIndexAtOffset(
        text: String,
        offset: Int,
        locale: Locale,
    ): Int? {
        val sentences = logicalSentences(text, locale)
        val clamped = offset.coerceIn(0, text.length)
        return when {
            sentences.isEmpty() -> null
            clamped == text.length -> sentences.lastIndex
            else -> sentences.indexOfFirst { clamped >= it.start && clamped < it.end }.takeIf { it >= 0 }
        }
    }

    private val commonTitleAbbreviations =
        setOf(
            "dr.",
            "mr.",
            "mrs.",
            "ms.",
            "prof.",
            "sr.",
            "jr.",
        )

    fun chunk(
        text: String,
        locale: Locale,
        maxChunkLength: Int = TextToSpeech.getMaxSpeechInputLength(),
        leadingChunkReserve: Int = 0,
    ): List<TtsChunk> {
        require(maxChunkLength > 0) { "maxChunkLength must be positive" }
        require(leadingChunkReserve >= 0) { "leadingChunkReserve must be non-negative" }
        // An oversized sender label degrades to a tighter first chunk instead
        // of crashing speak() over a long display name.
        val boundedReserve = leadingChunkReserve.coerceAtMost(maxChunkLength - 1)
        if (text.isBlank()) return emptyList()

        val sentences = logicalSentences(text, locale)

        // Every sentence-first chunk keeps the reserve, not just the message's
        // opening chunk: any logical sentence can become a navigation target,
        // and a cross-message target absorbs the sender announcement inline.
        val firstChunkMaxLength = maxChunkLength - boundedReserve
        return sentences
            .flatMapIndexed { sentenceIndex, sentence ->
                splitLongSentence(
                    sentence = sentence,
                    maxChunkLength = maxChunkLength,
                    firstChunkMaxLength = firstChunkMaxLength,
                ).map { piece -> sentenceIndex to piece }
            }.filter { (_, piece) -> piece.text.isNotBlank() }
            .mapIndexed { index, (sentenceIndex, piece) ->
                TtsChunk(
                    text = piece.text,
                    index = index,
                    sentenceIndex = sentenceIndex,
                    sourceStart = piece.start,
                    sourceEnd = piece.end,
                    sourceText = text,
                    locale = locale,
                )
            }
    }

    private fun logicalSentences(
        text: String,
        locale: Locale,
    ): List<TextSlice> {
        if (text.isBlank()) return emptyList()
        val iterator = BreakIterator.getSentenceInstance(locale).apply { setText(text) }
        val sentences = mutableListOf<TextSlice>()
        var pendingStart: Int? = null
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val candidate = text.trimmedSlice(start, end)
            if (candidate != null) {
                if (candidate.text.endsWithCommonTitleAbbreviation(locale)) {
                    if (pendingStart == null) pendingStart = candidate.start
                } else {
                    val sentenceStart = pendingStart ?: candidate.start
                    sentences += TextSlice(text, sentenceStart, candidate.end)
                    pendingStart = null
                }
            }
            start = end
            end = iterator.next()
        }
        pendingStart?.let { first ->
            text.trimmedSlice(first, text.length)?.let(sentences::add)
        }
        return sentences
    }

    private fun String.endsWithCommonTitleAbbreviation(locale: Locale): Boolean =
        trimEnd()
            .takeLastWhile { !it.isWhitespace() }
            .lowercase(locale) in commonTitleAbbreviations

    private fun splitLongSentence(
        sentence: TextSlice,
        maxChunkLength: Int,
        firstChunkMaxLength: Int = maxChunkLength,
    ): List<TextSlice> {
        var remainingStart = sentence.start
        if (sentence.length <= firstChunkMaxLength) return listOf(sentence)

        val chunks = mutableListOf<TextSlice>()
        var chunkLimit = firstChunkMaxLength
        while (sentence.end - remainingStart > chunkLimit) {
            val remaining = sentence.source.substring(remainingStart, sentence.end)
            val whitespaceBoundary =
                (chunkLimit downTo 1).firstOrNull { index -> remaining[index].isWhitespace() }
            val split = remainingStart + (whitespaceBoundary ?: safeHardSplitIndex(remaining, chunkLimit))
            sentence.source.trimmedSlice(remainingStart, split)?.let(chunks::add)
            remainingStart = split
            while (remainingStart < sentence.end && sentence.source[remainingStart].isWhitespace()) {
                remainingStart++
            }
            chunkLimit = maxChunkLength
        }
        sentence.source.trimmedSlice(remainingStart, sentence.end)?.let(chunks::add)
        return chunks
    }

    private data class TextSlice(
        val source: String,
        val start: Int,
        val end: Int,
    ) {
        val text: String
            get() = source.substring(start, end)

        val length: Int
            get() = end - start
    }

    private fun String.trimmedSlice(
        start: Int,
        end: Int,
    ): TextSlice? {
        var first = start
        var last = end
        while (first < last && this[first].isWhitespace()) first++
        while (last > first && this[last - 1].isWhitespace()) last--
        return if (first < last) TextSlice(this, first, last) else null
    }

    private fun safeHardSplitIndex(
        text: String,
        maxChunkLength: Int,
    ): Int =
        if (
            text[maxChunkLength - 1].isHighSurrogate() &&
            text[maxChunkLength].isLowSurrogate()
        ) {
            // A UTF-16 limit of one cannot contain a supplementary code point;
            // Android's real limit is much larger, but preserve valid text even
            // for that artificial test/injected value.
            if (maxChunkLength == 1) 2 else maxChunkLength - 1
        } else {
            maxChunkLength
        }
}
