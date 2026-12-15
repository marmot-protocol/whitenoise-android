package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMappingKind
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMode
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import java.text.BreakIterator

/** Generation-scoped engine payloads and their reversible visible-word mappings. */
internal class TtsRangeTracker {
    private val submittedChunks = mutableMapOf<Int, TrackedChunk>()

    fun clear() {
        submittedChunks.clear()
    }

    fun record(chunk: TtsChunk) {
        submittedChunks[chunk.index] = TrackedChunk(chunk)
    }

    fun remove(chunkIndex: Int) {
        submittedChunks.remove(chunkIndex)
    }

    /** The exact engine payload recorded for [chunkIndex], if still tracked. */
    fun submitted(chunkIndex: Int): TtsChunk? = submittedChunks[chunkIndex]?.chunk

    fun fallbackPassage(chunk: TtsChunk): TtsPassage? =
        if (chunk.messageIdHex.isEmpty() || chunk.visibleSpans.isEmpty()) {
            null
        } else {
            TtsPassage(
                messageIdHex = chunk.messageIdHex,
                sentenceIndex = chunk.sentenceIndex,
                projectionId = chunk.projectionId,
                timelineAt = chunk.timelineAt,
            )
        }

    fun passageForRange(
        chunk: TtsChunk,
        callbackStart: Int,
        callbackEnd: Int,
    ): TtsPassage? {
        val fallback = fallbackPassage(chunk) ?: return null
        val visibleWord = submittedChunks[chunk.index]?.visibleWordForRange(callbackStart, callbackEnd)
        return fallback.copy(visibleWord = visibleWord.orEmpty())
    }
}

/**
 * Per-chunk cached span ordering and BreakIterators. Owned exclusively by [TtsRangeTracker]
 * under the controller monitor lock, eliminating O(sourceText.length) iterator construction and
 * span sorting on every `onRangeStart` word callback.
 */
private class TrackedChunk(
    val chunk: TtsChunk,
) {
    private val spanIndex: SpokenSpanIndex by lazy(LazyThreadSafetyMode.NONE) {
        SpokenSpanIndex(chunk.visibleSpans.sortedBy { it.spoken.start })
    }
    private val replacementSpans: List<TtsSpokenTextSpan> by lazy(LazyThreadSafetyMode.NONE) {
        spanIndex.spans.filter { it.kind == SpeechMappingKind.Replacement }
    }
    private val sourceWordIterator: BreakIterator by lazy(LazyThreadSafetyMode.NONE) {
        BreakIterator.getWordInstance(chunk.locale).apply { setText(chunk.sourceText) }
    }
    private val sourceCharIterator: BreakIterator by lazy(LazyThreadSafetyMode.NONE) {
        BreakIterator.getCharacterInstance(chunk.locale).apply { setText(chunk.sourceText) }
    }
    private val chunkWordIterator: BreakIterator by lazy(LazyThreadSafetyMode.NONE) {
        BreakIterator.getWordInstance(chunk.locale).apply { setText(chunk.text) }
    }
    private val chunkCharIterator: BreakIterator by lazy(LazyThreadSafetyMode.NONE) {
        BreakIterator.getCharacterInstance(chunk.locale).apply { setText(chunk.text) }
    }

    @Suppress("ReturnCount")
    fun visibleWordForRange(
        callbackStart: Int,
        callbackEnd: Int,
    ): List<TtsVisibleTextSpan>? {
        replacementWordForRange(callbackStart, callbackEnd)?.let { return it }
        val sourceWord = chunk.sourceWordRange(callbackStart, callbackEnd) ?: return null
        if (!chunk.sourceText.isCompleteGraphemeWord(sourceWord, sourceCharIterator, sourceWordIterator)) {
            return null
        }
        return spanIndex.visibleRange(callbackStart, callbackEnd)
    }

    private fun replacementWordForRange(
        callbackStart: Int,
        callbackEnd: Int,
    ): List<TtsVisibleTextSpan>? {
        if (replacementSpans.isEmpty()) return null
        val replacements =
            replacementSpans.filter {
                it.spoken.start < callbackEnd && it.spoken.end > callbackStart
            }
        val replacement = replacements.firstOrNull()
        val valid =
            replacement != null &&
                replacements.all { it.spoken == replacement.spoken } &&
                validReplacementRange(replacement, callbackStart, callbackEnd) &&
                chunkWordIterator.isBoundary(callbackStart) &&
                chunkWordIterator.isBoundary(callbackEnd)
        return if (valid) replacements.map { it.visible }.distinct() else null
    }

    private fun validReplacementRange(
        span: TtsSpokenTextSpan,
        start: Int,
        end: Int,
    ): Boolean {
        val inBounds =
            start >= maxOf(chunk.senderPrefix?.end ?: 0, span.spoken.start) &&
                end <= minOf(chunk.text.length, span.spoken.end) &&
                end > start
        return inBounds &&
            chunk.text.isUtf16Boundary(start) &&
            chunk.text.isGraphemeBoundary(start, chunkCharIterator) &&
            chunk.text.isUtf16Boundary(end) &&
            chunk.text.isGraphemeBoundary(end, chunkCharIterator)
    }

    private fun TtsChunk.sourceWordRange(
        callbackStart: Int,
        callbackEnd: Int,
    ): TtsTextRange? {
        val bodyStart = senderPrefix?.end ?: 0
        val bodyLength = text.length - bodyStart
        val valid =
            callbackStart >= 0 &&
                callbackEnd > callbackStart &&
                callbackEnd <= text.length &&
                bodyStart in 0..text.length &&
                callbackStart >= bodyStart &&
                sourceStart >= 0 &&
                sourceEnd <= sourceText.length &&
                sourceEnd - sourceStart == bodyLength
        return if (valid) {
            TtsTextRange(
                start = sourceStart + callbackStart - bodyStart,
                end = sourceStart + callbackEnd - bodyStart,
            )
        } else {
            null
        }
    }
}

/** Prefix-max interval index over spans sorted by `spoken.start` for O(log N) overlap queries. */
private class SpokenSpanIndex(
    val spans: List<TtsSpokenTextSpan>,
) {
    private val prefixMaxEnd =
        IntArray(spans.size).also { array ->
            var runningMax = Int.MIN_VALUE
            for (index in spans.indices) {
                val end = spans[index].spoken.end
                if (end > runningMax) runningMax = end
                array[index] = runningMax
            }
        }

    /** Maps a contiguous spoken range `[start, end)` to merged visible leaf spans, or null on any gap. */
    fun visibleRange(
        start: Int,
        end: Int,
    ): List<TtsVisibleTextSpan>? {
        val visible = ArrayList<TtsVisibleTextSpan>(2)
        val covered =
            walkContiguous(start, end) { span, overlapStart, overlapEnd ->
                val visibleStart = span.visible.start + (overlapStart - span.spoken.start)
                val next =
                    TtsVisibleTextSpan(
                        leafId = span.visible.leafId,
                        start = visibleStart,
                        end = visibleStart + (overlapEnd - overlapStart),
                    )
                val previous = visible.lastOrNull()
                if (previous?.leafId == next.leafId && previous.end == next.start) {
                    visible[visible.lastIndex] = previous.copy(end = next.end)
                } else {
                    visible += next
                }
            }
        return visible.takeIf { covered && it.isNotEmpty() }
    }

    /** True when indexed spans cover `[start, end)` contiguously without gaps. */
    fun coversSpokenRange(
        start: Int,
        end: Int,
    ): Boolean = walkContiguous(start, end) { _, _, _ -> }

    private inline fun walkContiguous(
        start: Int,
        end: Int,
        onOverlap: (TtsSpokenTextSpan, Int, Int) -> Unit,
    ): Boolean {
        var cursor = start
        var index = firstOverlappingIndex(start)
        while (index < spans.size && spans[index].spoken.start < end) {
            val span = spans[index]
            val overlapStart = maxOf(start, span.spoken.start)
            val overlapEnd = minOf(end, span.spoken.end)
            if (overlapStart < overlapEnd) {
                if (overlapStart != cursor) return false
                onOverlap(span, overlapStart, overlapEnd)
                cursor = overlapEnd
            }
            index++
        }
        return cursor == end
    }

    /** Binary searches [prefixMaxEnd] for the smallest index where a span reaches past [start]. */
    private fun firstOverlappingIndex(start: Int): Int {
        var low = 0
        var high = prefixMaxEnd.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (prefixMaxEnd[mid] <= start) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }
}

/**
 * Counts only complete words for which an engine callback could produce the
 * same contiguous visible mapping accepted by [TtsRangeTracker]. Mid-word
 * fragments are not answerable evidence: no callback confined to them can
 * satisfy [isCompleteGraphemeWord].
 */
internal fun TtsChunk.answerableLength(): Int {
    val validSource = sourceStart in 0 until sourceEnd && sourceEnd <= sourceText.length
    if (!validSource) return 0

    val bodyStart = senderPrefix?.end ?: 0
    val words = BreakIterator.getWordInstance(locale).apply { setText(sourceText) }
    val chars = BreakIterator.getCharacterInstance(locale).apply { setText(sourceText) }
    val spanIndex = SpokenSpanIndex(visibleSpans.sortedBy { it.spoken.start })
    var start = if (sourceStart == 0) words.first() else words.following(sourceStart - 1)
    var end = if (start != BreakIterator.DONE) words.following(start) else BreakIterator.DONE
    var answerable = 0
    while (end != BreakIterator.DONE && end <= sourceEnd) {
        val callbackStart = bodyStart + start - sourceStart
        val callbackEnd = bodyStart + end - sourceStart
        val isComplete = sourceText.isCompleteGraphemeWord(TtsTextRange(start, end), chars, words)
        if (isComplete && spanIndex.coversSpokenRange(callbackStart, callbackEnd)) {
            answerable += sourceText.alphanumericCodePointCount(start, end)
        }
        start = end
        end = words.following(start)
    }
    return answerable
}

private fun String.alphanumericCodePointCount(
    start: Int,
    end: Int,
): Int {
    var offset = start
    var count = 0
    while (offset < end) {
        val codePoint = codePointAt(offset)
        if (Character.isLetterOrDigit(codePoint)) count++
        offset += Character.charCount(codePoint)
    }
    return count
}

private fun String.isCompleteGraphemeWord(
    range: TtsTextRange,
    charIterator: BreakIterator,
    wordIterator: BreakIterator,
): Boolean =
    isUtf16Boundary(range.start) &&
        isUtf16Boundary(range.end) &&
        isGraphemeBoundary(range.start, charIterator) &&
        isGraphemeBoundary(range.end, charIterator) &&
        isCompleteWord(range.start, range.end, wordIterator)

private fun String.isUtf16Boundary(index: Int): Boolean =
    index == 0 ||
        index == length ||
        !(this[index - 1].isHighSurrogate() && this[index].isLowSurrogate())

private fun String.isGraphemeBoundary(
    index: Int,
    charIterator: BreakIterator,
): Boolean {
    val edge = index == 0 || index == length
    if (edge) return true
    val current = codePointAt(index)
    val previous = codePointBefore(index)
    val joinsCluster =
        current == ZERO_WIDTH_JOINER ||
            previous == ZERO_WIDTH_JOINER ||
            current.isCombiningCodePoint() ||
            current.isVariationSelector() ||
            current.isEmojiModifier()
    return !joinsCluster && charIterator.isBoundary(index)
}

private fun String.isCompleteWord(
    start: Int,
    end: Int,
    wordIterator: BreakIterator,
): Boolean {
    if (!wordIterator.isBoundary(start) || wordIterator.following(start) != end) return false

    var offset = start
    var completeWord = false
    while (offset < end && !completeWord) {
        val codePoint = codePointAt(offset)
        completeWord = Character.isLetterOrDigit(codePoint)
        offset += Character.charCount(codePoint)
    }
    return completeWord
}

private fun Int.isCombiningCodePoint(): Boolean =
    when (Character.getType(this)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true

        else -> false
    }

private fun Int.isVariationSelector(): Boolean =
    this in VARIATION_SELECTOR_START..VARIATION_SELECTOR_END ||
        this in SUPPLEMENTARY_VARIATION_SELECTOR_START..SUPPLEMENTARY_VARIATION_SELECTOR_END

private fun Int.isEmojiModifier(): Boolean = this in EMOJI_MODIFIER_START..EMOJI_MODIFIER_END

private const val ZERO_WIDTH_JOINER = 0x200D
private const val VARIATION_SELECTOR_START = 0xFE00
private const val VARIATION_SELECTOR_END = 0xFE0F
private const val SUPPLEMENTARY_VARIATION_SELECTOR_START = 0xE0100
private const val SUPPLEMENTARY_VARIATION_SELECTOR_END = 0xE01EF
private const val EMOJI_MODIFIER_START = 0x1F3FB
private const val EMOJI_MODIFIER_END = 0x1F3FF

/** Half-open UTF-16 range. Android TTS callbacks use the same coordinate space. */
data class TtsTextRange(
    val start: Int,
    val end: Int,
) {
    init {
        require(start >= 0 && end >= start) { "text ranges must be ordered and non-negative" }
    }
}

/** Stable coordinate inside one visible rendered-text leaf. */
data class TtsVisibleTextSpan(
    val leafId: String,
    val start: Int,
    val end: Int,
) {
    init {
        require(leafId.isNotEmpty()) { "visible leaf ids must not be empty" }
        require(start >= 0 && end > start) { "visible spans must be non-empty and ordered" }
    }
}

/** Reversible mapping from submitted speech text to rendered visible text. */
data class TtsSpokenTextSpan(
    val spoken: TtsTextRange,
    val visible: TtsVisibleTextSpan,
    val kind: SpeechMappingKind = SpeechMappingKind.Identity,
) {
    init {
        require(spoken.end > spoken.start) { "spoken spans must be non-empty" }
        require(
            kind != SpeechMappingKind.Identity ||
                spoken.end - spoken.start == visible.end - visible.start,
        ) {
            "spoken and visible spans must cover the same UTF-16 length"
        }
    }
}

/**
 * Stable visible passage for the active queue position. An empty [visibleWord]
 * is the deterministic sentence fallback; a non-empty list identifies one
 * complete visible word, even when formatting splits it across several leaves.
 */
data class TtsPassage(
    val messageIdHex: String,
    val sentenceIndex: Int,
    /** Stable identity of the rendered projection these coordinates address. */
    val projectionId: String = "",
    /** Canonical conversation position used to remount a paged-out row. */
    val timelineAt: ULong = 0uL,
    val visibleWord: List<TtsVisibleTextSpan> = emptyList(),
)

/** One speakable backlog message, resolved for read-aloud scripting. */
data class TtsSpeakableEntry(
    val senderKey: String,
    val senderDisplayName: String,
    val text: String,
    // Stable conversation identity, empty for ad-hoc speech (previews, tests).
    val messageIdHex: String = "",
    // Timeline position of the source record, 0 for ad-hoc speech. Anchor
    // recovery pages toward this in either direction after the loaded window
    // drifted away from the queue.
    val timelineAt: ULong = 0uL,
    // Global offsets into [text]. Projection punctuation and removed URLs have
    // no mapping and therefore do not appear here.
    val spokenTextSpans: List<TtsSpokenTextSpan> = emptyList(),
    /** Changes whenever visible-leaf coordinates for this projection change. */
    val projectionId: String = "",
    val visibleLeaves: Map<String, String> = emptyMap(),
    val speechMode: SpeechMode = SpeechMode.Default,
    val speechRoles: Map<String, SpeechSourceRun> = emptyMap(),
    /** Attachment metadata stays separate from sender identity; document speech starts directly with its body. */
    val attachmentDisplayName: String? = null,
    /** Canonical authored source; null for ad-hoc speech without a message renderer. */
    val sourceText: String? = null,
    val mentionPresentation: TtsMentionPresentation? = null,
    /** Known roster size including self; null preserves introductions for an unresolved roster. */
    val conversationMemberCount: Int? = null,
)

// A hazard bound, not a feature knob: an inflated unread count would anchor
// the backlog at ancient history and read it aloud — a louder failure than
// the misplaced scroll the same corruption already causes.
const val TTS_AUTO_READ_MAX_MESSAGES = 50

/** Filters blank entries and applies the auto-read ceiling. */
fun boundedSpeakableEntries(entries: List<TtsSpeakableEntry>): List<TtsSpeakableEntry> =
    entries
        .filter { it.text.isNotBlank() }
        .take(TTS_AUTO_READ_MAX_MESSAGES)
