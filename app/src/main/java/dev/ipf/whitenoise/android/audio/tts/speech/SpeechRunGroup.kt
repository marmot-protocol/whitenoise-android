package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange

/** Source offsets and narration for one contiguous group of projected leaves. */
internal class SpeechRunGroup(
    private val group: List<SpeechSourceRun>,
    private val context: SpeechContext,
) {
    val source = group.joinToString("") { it.text }
    private val starts = group.runningFold(0) { offset, run -> offset + run.text.length }.dropLast(1)
    private val isCodeBlock = group.size == 1 && group[0].role == SpeechRole.CodeBlock
    private val codeLexed =
        if (isCodeBlock && context.mode != SpeechMode.LiteralCode) {
            CodeBlockLexer.lexBlock(source, group[0].languageTag)
        } else {
            emptyList()
        }
    private val announceCodeIndent =
        isCodeBlock &&
            context.mode != SpeechMode.LiteralCode &&
            CodeSpeech.shouldAnnounceIndent(source, group[0].languageTag)

    /** Ranges within [source] owned by inline-code runs that must not be split by sentence punctuation. */
    val inlineCodeRanges: List<TtsTextRange> =
        group.indices.mapNotNull { index ->
            val run = group[index]
            if (run.role == SpeechRole.InlineCode && run.text.isNotEmpty()) {
                TtsTextRange(starts[index], starts[index] + run.text.length)
            } else {
                null
            }
        }

    /** Narrates [sentence] within this contiguous run group and returns its updated code indent width. */
    fun narrate(
        sentence: SpeechSentence,
        previousIndent: Int,
    ): Pair<VerbalizedText, Int> =
        when {
            isCodeBlock -> narrateCodeBlockSentence(sentence, previousIndent)
            group.all { it.role == SpeechRole.Prose } -> {
                val a = sentence.source.start
                val b = sentence.source.end
                val value = SpokenForms.verbalize(source.substring(a, b), group.first().leafId, context)
                mapSources(value, a) to previousIndent
            }
            group.size == 1 -> {
                val run = group.first()
                val a = sentence.source.start
                val b = sentence.source.end
                val value = CodeSpeech.narrate(source.substring(a, b), run.leafId, run.languageTag, run.role, context)
                mapSources(value, a) to previousIndent
            }
            else -> narrateInlineRange(sentence.source.start, sentence.source.end) to previousIndent
        }

    /** Narrates a mixed Prose + InlineCode slice `[start, end)` within a single utterance. */
    fun narrateInlineRange(
        start: Int,
        end: Int,
    ): VerbalizedText {
        val builder = NarrationBuilder()
        var support = SpeechLocaleSupport.Verbalized
        var index = firstRunIndexCovering(start)
        while (index < group.size && starts[index] < end) {
            if (group[index].role == SpeechRole.InlineCode) {
                val run = group[index]
                val sliceStart = maxOf(start, starts[index])
                val sliceEnd = minOf(end, starts[index] + run.text.length)
                if (sliceStart < sliceEnd) {
                    val value =
                        CodeSpeech.narrate(
                            source.substring(sliceStart, sliceEnd),
                            run.leafId,
                            run.languageTag,
                            SpeechRole.InlineCode,
                            context,
                        )
                    if (value.localeSupport == SpeechLocaleSupport.Literal) support = SpeechLocaleSupport.Literal
                    builder.append(shiftRunSources(value, sliceStart - starts[index]))
                }
                index++
            } else {
                val proseStart = maxOf(start, starts[index])
                var proseEnd = minOf(end, starts[index] + group[index].text.length)
                val firstLeaf = group[index].leafId
                index++
                while (index < group.size && starts[index] < end && group[index].role != SpeechRole.InlineCode) {
                    proseEnd = minOf(end, starts[index] + group[index].text.length)
                    index++
                }
                if (proseStart < proseEnd) {
                    val value = SpokenForms.verbalize(source.substring(proseStart, proseEnd), firstLeaf, context)
                    if (value.localeSupport == SpeechLocaleSupport.Literal) support = SpeechLocaleSupport.Literal
                    builder.append(mapSources(value, proseStart))
                }
            }
        }
        return builder.build(support)
    }

    /** Returns the updated indent level after skipping a previously prepared sentence during continuation resume. */
    fun indentAfterSkipped(
        sentence: SpeechSentence,
        previousIndent: Int,
    ): Int {
        if (!announceCodeIndent) return previousIndent
        val run = group.first()
        val lex = findLexLine(sentence.source.start)
        val fullLine = source.substring(lex.lineStart, lex.lineEnd)
        val narrated = CodeSpeech.narrateLexedLine(fullLine, lex, run.leafId, run.languageTag, context)
        return nextCodeIndent(sentence, lex, narrated, previousIndent)
    }

    /** Narrates one segmented line of a code block using pre-lexed block state, framing, and optional indents. */
    private fun narrateCodeBlockSentence(
        sentence: SpeechSentence,
        previousIndent: Int,
    ): Pair<VerbalizedText, Int> {
        val run = group.first()
        val lex = findLexLine(sentence.source.start)
        val fullLine = source.substring(lex.lineStart, lex.lineEnd)
        val narrated = CodeSpeech.narrateLexedLine(fullLine, lex, run.leafId, run.languageTag, context)
        if (narrated.localeSupport != SpeechLocaleSupport.Verbalized || narrated.text.isBlank()) {
            return narrated to previousIndent
        }
        val builder = NarrationBuilder()
        if (sentence.ordinal == 0) builder.add(CodeSpeech.framingCue(run.languageTag))
        val nextIndent = nextCodeIndent(sentence, lex, narrated, previousIndent)
        if (nextIndent > previousIndent) builder.add("Indent. ")
        if (nextIndent < previousIndent) builder.add("Dedent. ")
        builder.append(narrated)
        return builder.build(narrated.localeSupport) to nextIndent
    }

    /** Computes the next indent width for one code-block line, shared by live narration and continuation resume. */
    private fun nextCodeIndent(
        sentence: SpeechSentence,
        lex: CodeLineLex,
        narrated: VerbalizedText,
        previousIndent: Int,
    ): Int {
        val isAudible = narrated.localeSupport == SpeechLocaleSupport.Verbalized && narrated.text.isNotBlank()
        val tracksIndent = announceCodeIndent && isAudible && !CodeBlockLexer.isBlockCommentContinuation(lex.segments)
        return if (tracksIndent) {
            CodeSpeech.indentWidth(source, lex.lineStart, sentence.source.start)
        } else {
            previousIndent
        }
    }

    /** Locates the pre-lexed line covering [offset] in [source] via binary search. */
    private fun findLexLine(offset: Int): CodeLineLex =
        codeLexed[
            lastIndexAtOrBefore(codeLexed.size, offset) { codeLexed[it].lineStart },
        ]

    /** Shifts leaf-local source spans of a single inline-code slice by [delta]. */
    private fun shiftRunSources(
        value: VerbalizedText,
        delta: Int,
    ): VerbalizedText =
        if (delta == 0) {
            value
        } else {
            value.copy(
                runs =
                    value.runs.map { origin ->
                        if (origin.kind == SpeechMappingKind.Synthetic) {
                            origin
                        } else {
                            origin.copy(
                                sources =
                                    origin.sources.map {
                                        it.copy(start = it.start + delta, end = it.end + delta)
                                    },
                            )
                        }
                    },
            )
        }

    /** Maps group-local offsets in [value] shifted by [a] back onto member leaf coordinates. */
    private fun mapSources(
        value: VerbalizedText,
        a: Int,
    ): VerbalizedText =
        value.copy(
            runs =
                value.runs.map { origin ->
                    if (origin.kind == SpeechMappingKind.Synthetic) {
                        origin
                    } else {
                        val spans =
                            origin.sources.flatMap { span ->
                                mapSpan(span.start + a, span.end + a, origin.kind)
                            }
                        if (spans.isEmpty()) {
                            origin.copy(sources = emptyList(), kind = SpeechMappingKind.Synthetic)
                        } else {
                            origin.copy(sources = spans)
                        }
                    }
                },
        )

    /** Maps group-local offsets `[first, last)` back onto individual member leaf spans via binary search. */
    private fun mapSpan(
        first: Int,
        last: Int,
        kind: SpeechMappingKind,
    ): List<SpeechSourceSpan> {
        if (group.size == 1) {
            val left = maxOf(first, 0)
            val right = minOf(last, group[0].text.length)
            return if (left < right) listOf(SpeechSourceSpan(group[0].leafId, left, right)) else emptyList()
        }
        val result = ArrayList<SpeechSourceSpan>(2)
        var index = firstRunIndexCovering(first)
        while (index < group.size && starts[index] < last) {
            var left = maxOf(first, starts[index])
            var right = minOf(last, starts[index] + group[index].text.length)
            if (kind == SpeechMappingKind.Replacement) {
                while (left < right && source[left].isWhitespace()) left++
                while (right > left && source[right - 1].isWhitespace()) right--
            }
            if (left < right) {
                result += SpeechSourceSpan(group[index].leafId, left - starts[index], right - starts[index])
            }
            index++
        }
        return result
    }

    /** Binary search for the last run whose start offset is at or before [offset]. */
    private fun firstRunIndexCovering(offset: Int): Int = lastIndexAtOrBefore(starts.size, offset) { starts[it] }

    private inline fun lastIndexAtOrBefore(
        size: Int,
        offset: Int,
        startAt: (Int) -> Int,
    ): Int {
        var low = 0
        var high = size - 1
        var answer = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (startAt(mid) <= offset) {
                answer = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return answer
    }
}

data class PreparedRenderedHit(
    val leafId: String,
    val renderedText: String,
    val renderedOffset: Int,
)

sealed interface PreparedSeekTarget {
    data class Sentence(
        val sentenceId: String,
        val ordinal: Int,
    ) : PreparedSeekTarget

    data object NotSeekable : PreparedSeekTarget
}

object PreparedSeekResolver {
    private val URL_PATTERN = Regex("https?://\\S+")

    fun resolve(
        message: PreparedSpeechMessage,
        hit: PreparedRenderedHit,
    ): PreparedSeekTarget {
        val leaf = message.sourceRuns.singleOrNull { it.leafId == hit.leafId }
        return if (leaf == null || !isSeekable(leaf, hit)) {
            PreparedSeekTarget.NotSeekable
        } else {
            resolveSentence(message, hit)
        }
    }

    private fun isSeekable(
        leaf: SpeechSourceRun,
        hit: PreparedRenderedHit,
    ): Boolean {
        val validHit = leaf.text == hit.renderedText && hit.renderedOffset in 0..leaf.text.length
        val omittedLink =
            leaf.role == SpeechRole.Prose &&
                URL_PATTERN.findAll(leaf.text).any { hit.renderedOffset in it.range }
        return validHit && !omittedLink
    }

    private fun resolveSentence(
        message: PreparedSpeechMessage,
        hit: PreparedRenderedHit,
    ): PreparedSeekTarget {
        val id =
            message.canonicalSentenceIdForSource(hit.leafId, hit.renderedOffset)
                ?: message.sentences
                    .flatMap { it.utterance.originRuns }
                    .flatMap { it.sources }
                    .filter { it.leafId == hit.leafId }
                    .sortedBy { it.start }
                    .let { spans -> spans.firstOrNull { it.start >= hit.renderedOffset } ?: spans.lastOrNull() }
                    ?.let { message.canonicalSentenceIdForSource(it.leafId, it.start) }
        val sentence = message.sentences.firstOrNull { it.sentenceId == id } ?: return PreparedSeekTarget.NotSeekable
        return PreparedSeekTarget.Sentence(sentence.sentenceId, sentence.ordinal)
    }
}
