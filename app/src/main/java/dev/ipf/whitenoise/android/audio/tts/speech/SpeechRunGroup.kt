package dev.ipf.whitenoise.android.audio.tts.speech

/** Source offsets and narration for one contiguous group of projected leaves. */
internal class SpeechRunGroup(
    private val group: List<SpeechSourceRun>,
    private val context: SpeechContext,
) {
    val source = group.joinToString("") { it.text }
    private val starts = group.runningFold(0) { offset, run -> offset + run.text.length }.dropLast(1)

    /** Narrates [sentence] within this contiguous run group and returns its updated code indent width. */
    fun narrate(
        sentence: SpeechSentence,
        previousIndent: Int,
    ): Pair<VerbalizedText, Int> {
        val run = group.first()
        var nextIndent = previousIndent
        val a = sentence.source.start
        val b = sentence.source.end
        val text = source.substring(a, b)
        val value =
            if (run.role == SpeechRole.Prose) {
                SpokenForms.verbalize(text, run.leafId, context)
            } else {
                CodeSpeech.narrate(text, run.leafId, run.languageTag, run.role, context)
            }
        val mapped = mapSources(value, a)
        val narrated =
            if (run.role == SpeechRole.CodeBlock && mapped.localeSupport == SpeechLocaleSupport.Verbalized) {
                val lineStart = source.lastIndexOf('\n', a - 1) + 1
                val indent = CodeSpeech.indentWidth(source, lineStart, a)
                val builder = NarrationBuilder()
                if (indent > previousIndent) builder.add("Indent. ")
                if (indent < previousIndent) builder.add("Dedent. ")
                nextIndent = indent
                builder.append(mapped)
                builder.build(mapped.localeSupport)
            } else {
                mapped
            }
        return narrated to nextIndent
    }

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
    private fun firstRunIndexCovering(offset: Int): Int {
        var low = 0
        var high = starts.size - 1
        var answer = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= offset) {
                answer = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return answer
    }
}
