package dev.ipf.whitenoise.android.audio

import java.text.Normalizer

/** A shared run must be this long to prove that both transcripts are at the same moment of the audio. */
private const val ANCHOR_WORDS = 4
private const val ANCHOR_LETTERS = 12f

/** Right next to a gap a shorter run is enough. One word can also end one sentence and begin the next. */
private const val GAP_ANCHOR_WORDS = 2

/** What a shared word gains, which is more than any choice of place. */
private const val WORD_SCORE = 1_000_000L

/** What a word of the first transcript costs that the pieces lack or have differently, outside a gap. */
private const val DROPPED_WORD_COST = 2 * WORD_SCORE

/** One word, or one character of a script without spaces, with the punctuation and the space around it. */
private data class TranscriptWord(
    val key: String,
    val source: String,
    val start: Int,
    val end: Int,
    val independent: Boolean = false,
)

/** Equal words that start at [first] in the first transcript and at [second] in the pieces. */
private class SharedRun(
    val first: Int,
    val second: Int,
    val length: Int,
)

/**
 * Fills the places where a piece stayed without words from the first transcript of the same audio.
 *
 * [gaps] holds the index in [pieces] before which a piece is missing. Runs of words that both transcripts have show
 * which part of [first] belongs there. All of that part is kept: when the piece after the gap is spelled too
 * differently to match, its words appear twice, because [first] can also have ended inside the gap and words that
 * appear twice are better than lost ones. Elsewhere the longer reading stays, or both readings with
 * [preserveBothReadings].
 *
 * Null means that the alignment cannot fill a gap with words from [first]. This includes a gap behind unmatched
 * words, a gap left empty by a later match, and oversized alignments. With [endNeedsWords], the alignment must
 * also leave words from [first] at the end. With [keepAudioForSharedSingleWord], a sole word that the pieces
 * also heard cannot account for the missing audio.
 */
internal fun fillConversationDictationGaps(
    first: String,
    pieces: List<String>,
    gaps: Set<Int>,
    endNeedsWords: Boolean = false,
    preserveBothReadings: Boolean = false,
    keepAudioForSharedSingleWord: Boolean = false,
): String? =
    ConversationDictationGapAlignment
        .find(
            first,
            pieces,
            gaps,
            endNeedsWords,
            preserveBothReadings,
            keepAudioForSharedSingleWord,
        )?.text

/** The aligned text and the range that belongs to a missing piece when there is exactly one gap. */
internal data class ConversationDictationGapAlignment(
    val text: String,
    val firstTranscriptRange: IntRange?,
) {
    /** Offsets of the same words at the end of the gap in the first hearing and in the Retry. */
    data class RecoveredOverlap(
        val firstStart: Int,
        val retryStart: Int,
    ) {
        /** Keeps the saved opening ahead of new words unless the start of the Retry also matches uniquely. */
        fun mergeWithoutKnownOpening(
            first: String,
            gap: IntRange,
            retry: String,
        ): String {
            val before = first.substring(gap.first, firstStart)
            val retryPrefix = retry.substring(0, retryStart)
            val retryOpening = transcriptWords(retry).take(GAP_ANCHOR_WORDS).map(TranscriptWord::key)
            val firstWords = transcriptWords(first.substring(gap))
            val openingMatches = retryOpening.size == GAP_ANCHOR_WORDS && uniqueStart(firstWords, retryOpening) != null
            val prefix =
                if (openingMatches) {
                    preserveConversationDictationWords(before, retryPrefix)
                } else {
                    appendConversationDictationSegment(before, retryPrefix)
                }
            return joinReleasedGap(prefix, retry.substring(retryStart), "")
        }
    }

    companion object {
        /** Finds the first-hearing words that cover the gaps between recognized pieces. */
        fun find(
            first: String,
            pieces: List<String>,
            gaps: Set<Int>,
            endNeedsWords: Boolean = false,
            preserveBothReadings: Boolean = false,
            keepAudioForSharedSingleWord: Boolean = false,
        ): ConversationDictationGapAlignment? {
            val firstWords = transcriptWords(first)
            val pieceWords = mutableListOf<TranscriptWord?>()
            for (index in 0..pieces.size) {
                if (index in gaps) pieceWords.add(null)
                pieces.getOrNull(index)?.let { pieceWords += transcriptWords(it) }
            }
            val singleWord = firstWords.singleOrNull()
            val ambiguousGap =
                keepAudioForSharedSingleWord &&
                    singleWord != null &&
                    pieceWords.any { it?.key == singleWord.key }
            return if (ambiguousGap || firstWords.size.toLong() * pieceWords.size > MAX_RECOVERY_ALIGNMENT_PAIRS) {
                null
            } else {
                mergeGaps(firstWords, pieceWords, gaps.size == 1, endNeedsWords, preserveBothReadings)
            }
        }

        /** Keeps the original word range if one gap was filled. */
        private fun mergeGaps(
            firstWords: List<TranscriptWord>,
            pieceWords: List<TranscriptWord?>,
            singleGap: Boolean,
            endNeedsWords: Boolean,
            preserveBothReadings: Boolean,
        ): ConversationDictationGapAlignment? {
            val merged = mutableListOf<TranscriptWord>()
            var firstEnd = 0
            var pieceEnd = 0
            var firstTranscriptRange: IntRange? = null
            for (run in SharedRuns(firstWords, pieceWords).find() + SharedRun(firstWords.size, pieceWords.size, 0)) {
                val stretch = pieceWords.subList(pieceEnd, run.second)
                val inFirst = firstWords.subList(firstEnd, run.first)
                val gap = stretch.lastIndexOf(null)
                val gapNeedsWords = gap == 0 || (endNeedsWords && run.second == pieceWords.size)
                if (gap > 0 || (gapNeedsWords && inFirst.isEmpty())) return null
                if (gap == 0 && singleGap) {
                    firstTranscriptRange = inFirst.first().start until inFirst.last().end
                }
                merged += mergeStretch(inFirst, stretch, preserveBothReadings)
                firstEnd = run.first + run.length
                pieceEnd = run.second + run.length
                merged += pieceWords.subList(run.second, pieceEnd).filterNotNull()
            }
            return ConversationDictationGapAlignment(joinWords(merged), firstTranscriptRange)
        }

        /** Keeps a single first-hearing word separate when a different piece also heard it. */
        fun sharedSingleWordRange(
            first: String,
            otherPieces: List<String>,
        ): IntRange? {
            val word = transcriptWords(first).singleOrNull() ?: return null
            return (word.start until word.end).takeIf {
                otherPieces.any { piece -> conversationDictationKeepsWords(piece, first) }
            }
        }

        /**
         * Finds the unambiguous trailing passage of a gap in the recovered text.
         * A following span must still anchor the other side. Short shared phrases can be separate repetitions.
         */
        fun recoveredOverlap(
            first: String,
            overlap: IntRange,
            recovered: String,
            following: String,
        ): RecoveredOverlap? {
            val words = transcriptWords(first)
            val shared = words.filter { it.start in overlap }
            var letters = 0f
            val lastWord =
                shared.asReversed().indexOfFirst { word ->
                    letters += conversationDictationLetterCount(word.key)
                    letters >= ANCHOR_LETTERS
                }
            val anchor = shared.takeLast(maxOf(ANCHOR_WORDS, lastWord + 1))
            val keys = anchor.map(TranscriptWord::key)
            val right = words.filter { it.start > overlap.last }.take(GAP_ANCHOR_WORDS).map(TranscriptWord::key)
            val next = transcriptWords(following).take(GAP_ANCHOR_WORDS).map(TranscriptWord::key)
            val validAnchor = lastWord >= 0 && anchor.size >= ANCHOR_WORDS && right.size == GAP_ANCHOR_WORDS
            if (!validAnchor || right != next) return null
            val recoveredWords = transcriptWords(recovered)
            val firstStart = uniqueStart(words, keys)
            val retryStart = uniqueStart(recoveredWords, keys)
            return if (firstStart == null || retryStart == null) null else RecoveredOverlap(firstStart, retryStart)
        }

        private fun uniqueStart(
            words: List<TranscriptWord>,
            keys: List<String>,
        ): Int? =
            words
                .asSequence()
                .windowed(keys.size)
                .filter { run -> run.map(TranscriptWord::key) == keys }
                .take(2)
                .singleOrNull()
                ?.first()
                ?.start

        /** Joins an already placed gap and its neighbors without re-aligning phrases across the gap. */
        fun joinReleasedGap(
            before: String,
            gap: String,
            after: String,
        ): String =
            listOf(before, gap, after)
                .filter(String::isNotBlank)
                .reduce { left, right ->
                    val leftWords = transcriptWords(left)
                    val rightWords = transcriptWords(right)
                    if (leftWords.isEmpty() || rightWords.isEmpty()) {
                        appendConversationDictationSegment(left, right)
                    } else {
                        joinWords(leftWords + rightWords)
                    }
                }
    }
}

/**
 * Keeps the ordered words of both readings when the pieces cannot safely replace the first reading. Between shared
 * words, take the piece's words first: they are the part of the recording the recognizer already revisited.
 */
internal fun preserveConversationDictationWords(
    first: String,
    pieces: String,
): String {
    if (pieces.isBlank()) return first
    if (first.isBlank()) return pieces
    if (first == pieces) return pieces
    val firstWords = transcriptWords(first)
    val pieceWords = transcriptWords(pieces)
    if (firstWords.isEmpty() || pieceWords.isEmpty()) return appendConversationDictationSegment(pieces, first)
    if (pieceWords.keepsWords(firstWords)) return pieces
    if (firstWords.keepsWords(pieceWords)) return first
    if (firstWords.size.toLong() * pieceWords.size > MAX_RECOVERY_ALIGNMENT_PAIRS) {
        return appendConversationDictationSegment(pieces, first)
    }

    return joinWords(SharedRuns.mergeReadings(firstWords, pieceWords))
}

/** Keeps explicitly recovered pieces separate when there is no evidence that their words cover the same audio. */
internal fun preserveConversationDictationWords(
    first: String,
    pieces: List<String>,
    independentPositions: Set<Int>,
): String {
    val pieceText = pieces.fold("", ::appendConversationDictationSegment)
    if (first.isBlank() || pieceText.isBlank()) return preserveConversationDictationWords(first, pieceText)
    val firstWords = transcriptWords(first)
    val pieceWords =
        pieces.flatMapIndexed { index, piece ->
            val words = transcriptWords(piece)
            if (index in independentPositions) words.map { it.copy(independent = true) } else words
        }
    if (firstWords.isEmpty() ||
        pieceWords.isEmpty() ||
        firstWords.size.toLong() * pieceWords.size > MAX_RECOVERY_ALIGNMENT_PAIRS
    ) {
        return appendConversationDictationSegment(first, pieceText)
    }
    return joinWords(SharedRuns.mergeReadings(firstWords, pieceWords))
}

private const val MAX_RECOVERY_ALIGNMENT_PAIRS = 1_000_000L

/** Chooses for a stretch between two shared runs, which begins with null after a piece without words. */
private fun mergeStretch(
    first: List<TranscriptWord>,
    pieces: List<TranscriptWord?>,
    preserveBothReadings: Boolean,
): List<TranscriptWord> {
    val heard = pieces.filterNotNull()
    return when {
        heard.size < pieces.size -> first + heard
        preserveBothReadings -> SharedRuns.mergeReadings(first, heard)
        first.size > heard.size -> first
        else -> heard
    }
}

/**
 * The shared runs that cover the most words without crossing each other. A phrase can also be said twice, so a run
 * that would drop other words of [first] outside a gap has to be longer than what it drops. A short run counts only
 * right next to a gap. When a run fits in two places, the one that leaves more of [first] for the gap is chosen.
 */
private class SharedRuns(
    private val first: List<TranscriptWord>,
    private val pieces: List<TranscriptWord?>,
    preserveAll: Boolean = false,
) {
    companion object {
        /** Joins two readings of the same stretch while keeping the words of both. */
        fun mergeReadings(
            firstWords: List<TranscriptWord>,
            pieceWords: List<TranscriptWord>,
        ): List<TranscriptWord> {
            if (firstWords.isEmpty()) return pieceWords
            if (pieceWords.isEmpty()) return firstWords
            val merged = mutableListOf<TranscriptWord>()
            var firstEnd = 0
            var pieceEnd = 0
            for (run in SharedRuns(firstWords, pieceWords, preserveAll = true).find()) {
                merged.addUnmatchedWords(
                    firstWords.subList(firstEnd, run.first),
                    pieceWords.subList(pieceEnd, run.second),
                )
                firstEnd = run.first + run.length
                pieceEnd = run.second + run.length
                merged += pieceWords.subList(run.second, pieceEnd)
            }
            merged.addUnmatchedWords(
                firstWords.subList(firstEnd, firstWords.size),
                pieceWords.subList(pieceEnd, pieceWords.size),
            )
            return merged
        }

        /** Unmatched words from the first hearing can precede words from an independently recovered piece. */
        private fun MutableList<TranscriptWord>.addUnmatchedWords(
            first: List<TranscriptWord>,
            pieces: List<TranscriptWord>,
        ) {
            val boundary = pieces.indexOfFirst(TranscriptWord::independent).takeIf { it >= 0 } ?: pieces.size
            addAll(pieces.subList(0, boundary))
            addAll(first)
            addAll(pieces.subList(boundary, pieces.size))
        }
    }

    private val droppedWordCost = if (preserveAll) 0L else DROPPED_WORD_COST

    /** A single shared word is too weak to move first-pass words across a recovered piece. */
    private val minimumRun = if (preserveAll && pieces.none { it?.independent == true }) 1 else GAP_ANCHOR_WORDS
    private val requireAnchors = !preserveAll
    private val lengths = Array(first.size + 1) { IntArray(pieces.size + 1) }
    private val scores = Array(first.size + 1) { LongArray(pieces.size + 1) }
    private val firstGap = pieces.indexOf(null)
    private val lastGap = pieces.lastIndexOf(null)

    /** The letters of [first] before each place. */
    private val lettersBefore = first.runningFold(0f) { sum, word -> sum + conversationDictationLetterCount(word.key) }

    /** Scores every pair of places from the end, then follows the best choice from the start. */
    fun find(): List<SharedRun> {
        for (i in first.indices.reversed()) {
            scores[i][pieces.size] = scores[i + 1][pieces.size] - droppedWordCost
            for (j in pieces.indices.reversed()) {
                val piece = pieces[j]
                if (piece != null && !piece.independent && first[i].key == piece.key) {
                    lengths[i][j] = lengths[i + 1][j + 1] + 1
                }
                scores[i][j] = maxOf(otherScore(i, j), runScore(i, j) ?: Long.MIN_VALUE)
            }
        }
        return follow()
    }

    /** Collects the runs on the path with the best score. */
    private fun follow(): List<SharedRun> {
        val runs = mutableListOf<SharedRun>()
        var i = 0
        var j = 0
        while (i < first.size && j < pieces.size) {
            when (scores[i][j]) {
                runScore(i, j) -> {
                    val length = lengths[i][j]
                    runs += SharedRun(i, j, length)
                    i += length
                    j += length
                }
                scores[i][j + 1] -> j++
                scores[i + 1][j] - if (gapAt(j)) 0 else droppedWordCost -> i++
                else -> {
                    i++
                    j++
                }
            }
        }
        return runs
    }

    /** Whether a piece without words belongs at [j]. */
    private fun gapAt(j: Int) = j in pieces.indices && pieces[j] == null

    /** The best score when a run starts at both places, or null when none does. */
    private fun runScore(
        i: Int,
        j: Int,
    ): Long? {
        val length = lengths[i][j]
        val touchesGap = gapAt(j - 1) || gapAt(j + length)
        val long = length >= ANCHOR_WORDS && lettersBefore[i + length] - lettersBefore[i] >= ANCHOR_LETTERS
        val anchored = touchesGap || long
        if (length < minimumRun || requireAnchors && !anchored) return null
        return length * WORD_SCORE + placeScore(i, j) + scores[i + length][j + length]
    }

    /** Prefers the place that leaves more of [first] for the gap. */
    private fun placeScore(
        i: Int,
        j: Int,
    ): Int =
        when {
            j < firstGap -> -i
            j > lastGap -> i
            else -> 0
        }

    /** The best score when no run starts at both places. */
    private fun otherScore(
        i: Int,
        j: Int,
    ): Long =
        if (gapAt(j)) {
            maxOf(scores[i + 1][j], scores[i][j + 1])
        } else {
            maxOf(
                scores[i + 1][j] - droppedWordCost,
                scores[i + 1][j + 1] - if (first[i].key == pieces[j]?.key) 0 else droppedWordCost,
                scores[i][j + 1],
            )
        }
}

/** Words that follow each other in one transcript keep what is written between them. */
private fun joinWords(words: List<TranscriptWord>): String {
    val text = StringBuilder()
    var previous: TranscriptWord? = null
    for (word in words) {
        val raw = word.source.substring(word.start, word.end)
        val consecutive = previous != null && previous.source === word.source && previous.end == word.start
        val unspaced = text.isNotEmpty() && canJoinWithoutSpace(text.codePointBefore(text.length), raw.codePointAt(0))
        when {
            consecutive -> text.append(raw)
            unspaced -> text.append(raw.trim())
            else -> {
                val joined = appendConversationDictationSegment(text.toString(), raw.trim())
                text.clear()
                text.append(joined)
            }
        }
        previous = word
    }
    return text.trim().toString()
}

/** Keep separate numbers at a splice. Digits already adjacent in one reading stay together. */
private fun canJoinWithoutSpace(
    left: Int,
    right: Int,
): Boolean = isUnspaced(left) && isUnspaced(right) && !(Character.isDigit(left) && Character.isDigit(right))

internal enum class ConversationDictationReplayWords { Unchanged, Extended, Corrected }

/** Compares words in order and identifies a longer replay even if it also corrects the first transcript. */
internal fun compareConversationDictationReplayWords(
    first: String,
    text: String,
): ConversationDictationReplayWords {
    if (first == text) return ConversationDictationReplayWords.Unchanged
    val opening = transcriptWords(first).map(TranscriptWord::key)
    val words = transcriptWords(text).map(TranscriptWord::key)
    if (opening == words) return ConversationDictationReplayWords.Unchanged
    val openingSpelling = opening.joinToString("")
    val replaySpelling = words.joinToString("")
    if (replaySpelling == openingSpelling) return ConversationDictationReplayWords.Corrected
    if (words.size > opening.size) return ConversationDictationReplayWords.Extended

    // A joined word can hide an added word in the token count. The previous speech must end at a replay word boundary.
    val addsWordsAfterJoining =
        openingSpelling.isNotEmpty() &&
            replaySpelling.startsWith(openingSpelling) &&
            words
                .asSequence()
                .runningFold(0) { length, word -> length + word.length }
                .any { it == openingSpelling.length }
    return if (addsWordsAfterJoining || addsWordsAfterAWordJoinAndCorrection(opening, words)) {
        ConversationDictationReplayWords.Extended
    } else {
        ConversationDictationReplayWords.Corrected
    }
}

/** Whether [text] contains the words of [first] in their original order. */
internal fun conversationDictationKeepsWords(
    text: String,
    first: String,
): Boolean = transcriptWords(text).keepsWords(transcriptWords(first))

private fun List<TranscriptWord>.keepsWords(first: List<TranscriptWord>): Boolean {
    val words = first.iterator()
    var wanted = if (words.hasNext()) words.next().key else return true
    for (word in this) {
        if (word.key != wanted) continue
        if (!words.hasNext()) return true
        wanted = words.next().key
    }
    return false
}

/** Only combining marks attached to a letter or digit count towards its spelling. */
private val letterOrDigitWithMarks = Regex("[\\p{L}\\p{Nd}]\\p{M}*")

/** Cuts [text] before each space and around each character of a script without spaces. */
private fun transcriptWords(text: String): List<TranscriptWord> {
    val words = mutableListOf<TranscriptWord>()
    var start = 0

    /** Adds what was passed since the last word. Punctuation of its own stays with a word next to it. */
    fun finish(end: Int) {
        val spelling = letterOrDigitWithMarks.findAll(text.substring(start, end)).joinToString("") { it.value }
        val key = Normalizer.normalize(spelling.lowercase(), Normalizer.Form.NFC)
        when {
            key.isNotEmpty() -> words += TranscriptWord(key, text, start, end)
            words.isNotEmpty() -> words += words.removeAt(words.lastIndex).copy(end = end)
            else -> return
        }
        start = end
    }

    /** Whether [codePoint] after [previous] begins the next word. */
    fun startsWord(
        codePoint: Int,
        previous: Int,
    ): Boolean =
        Character.isWhitespace(codePoint) ||
            Character.isLetterOrDigit(codePoint) &&
            !Character.isWhitespace(previous) &&
            (isUnspaced(codePoint) || isUnspaced(previous))

    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        if (index > start && startsWord(codePoint, text.codePointBefore(index))) finish(index)
        index += Character.charCount(codePoint)
    }
    finish(text.length)
    return words
}

/** Scripts that write words without spaces between them, with their punctuation. */
private fun isUnspaced(codePoint: Int): Boolean =
    when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI,
        Character.UnicodeScript.LAO,
        Character.UnicodeScript.KHMER,
        Character.UnicodeScript.MYANMAR,
        -> true
        else ->
            when (Character.UnicodeBlock.of(codePoint)) {
                Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION,
                Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS,
                -> true
                else -> false
            }
    }
