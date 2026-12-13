package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import java.text.BreakIterator
import java.util.Locale

data class SpeechSentence(
    val id: String,
    val ordinal: Int,
    val source: TtsTextRange,
    val role: SpeechRole,
)

/** Splits prose into sentences while keeping inline code, abbreviations, ellipses, and code lines intact. */
object SpeechSentenceSegmenter {
    private val alwaysNonTerminalAbbreviations =
        setOf("dr.", "mr.", "mrs.", "ms.", "prof.", "sr.", "jr.", "e.g.", "i.e.", "vs.", "fig.", "approx.")
    private val lowercaseContinuationAbbreviations =
        setOf("a.m.", "p.m.", "u.s.", "etc.", "inc.")
    private const val OPENING_DELIMITERS = "([{\"'“‘"
    private const val ELLIPSIS_LENGTH = 3

    /** Segments [source] into ordered sentences, never splitting inside [protectedRanges] or non-prose roles. */
    fun segment(
        source: String,
        role: SpeechRole,
        context: SpeechContext,
        revisionId: String,
        protectedRanges: List<TtsTextRange> = emptyList(),
    ): List<SpeechSentence> {
        if (usesLocaleAwareBoundaries(role, context)) {
            return localeAwareSegments(source, role, context, revisionId, protectedRanges)
        }
        val ranges = mutableListOf<TtsTextRange>()
        var start = 0
        var i = 0
        while (i < source.length) {
            if (source[i] == '\n') {
                trimmedRange(source, start, i)?.let(ranges::add)
                start = i + 1
            } else {
                val breakEnd = sentenceBreakEnd(source, start, i, role, protectedRanges)
                if (breakEnd != null) {
                    trimmedRange(source, start, breakEnd)?.let(ranges::add)
                    start = breakEnd
                    i = breakEnd - 1
                }
            }
            i++
        }
        trimmedRange(source, start, source.length)?.let(ranges::add)
        return ranges.mapIndexed { ordinal, range ->
            SpeechSentence("$revisionId:${context.verbalizerVersion}:$ordinal:${range.start}", ordinal, range, role)
        }
    }

    /** Returns the sentence end offset when [index] terminates a prose sentence, or null otherwise. */
    private fun sentenceBreakEnd(
        source: String,
        start: Int,
        index: Int,
        role: SpeechRole,
        protectedRanges: List<TtsTextRange>,
    ): Int? {
        if (role != SpeechRole.Prose || source[index] !in ".!?" || isProtected(index, protectedRanges)) return null
        return punctuationEnd(source, index, protectedRanges)
            ?.takeUnless { isNonTerminalPeriod(source, start, index, it) }
    }

    /** Trims leading and trailing whitespace within `[start, end)` and returns null if blank. */
    private fun trimmedRange(
        source: String,
        start: Int,
        end: Int,
    ): TtsTextRange? {
        var a = start
        var b = end
        while (a < b && source[a].isWhitespace()) a++
        while (b > a && source[b - 1].isWhitespace()) b--
        return if (a < b) TtsTextRange(a, b) else null
    }

    /** Returns true when non-English [BreakIterator] sentence splitting should be used for [role]. */
    private fun usesLocaleAwareBoundaries(
        role: SpeechRole,
        context: SpeechContext,
    ): Boolean = role == SpeechRole.Prose && context.voiceLocale.language != Locale.ENGLISH.language

    /** Segments non-English prose via [BreakIterator] while keeping [protectedRanges] atomic. */
    private fun localeAwareSegments(
        source: String,
        role: SpeechRole,
        context: SpeechContext,
        revisionId: String,
        protectedRanges: List<TtsTextRange>,
    ): List<SpeechSentence> {
        val iterator = BreakIterator.getSentenceInstance(context.voiceLocale).apply { setText(source) }
        val ranges = mutableListOf<TtsTextRange>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            while (end != BreakIterator.DONE && isStrictProtectedBoundary(end, protectedRanges)) {
                end = iterator.next()
            }
            val limit = if (end == BreakIterator.DONE) source.length else end
            trimmedRange(source, start, limit)?.let(ranges::add)
            start = limit
            end = if (end == BreakIterator.DONE) BreakIterator.DONE else iterator.next()
        }
        return ranges.mapIndexed { ordinal, range ->
            SpeechSentence("$revisionId:${context.verbalizerVersion}:$ordinal:${range.start}", ordinal, range, role)
        }
    }

    /** Returns true when [index] falls inside any protected inline-code range. */
    private fun isProtected(
        index: Int,
        protectedRanges: List<TtsTextRange>,
    ): Boolean = protectedRanges.any { index in it.start until it.end }

    /** Returns true when a BreakIterator cut at [boundary] would split inside a protected inline-code range. */
    private fun isStrictProtectedBoundary(
        boundary: Int,
        protectedRanges: List<TtsTextRange>,
    ): Boolean = protectedRanges.any { boundary in (it.start + 1) until it.end }

    /** Advances past closing quotes or brackets after sentence punctuation, never stepping into [protectedRanges]. */
    private fun punctuationEnd(
        source: String,
        i: Int,
        protectedRanges: List<TtsTextRange>,
    ): Int? {
        var end = i + 1
        while (end < source.length && !isProtected(end, protectedRanges) && source[end] in "\"'”’)]") end++
        return end.takeIf { it == source.length || source[it].isWhitespace() }
    }

    /** Returns true when the period at [i] belongs to an abbreviation or a lowercase-continued ellipsis. */
    private fun isNonTerminalPeriod(
        source: String,
        start: Int,
        i: Int,
        end: Int,
    ): Boolean {
        val next = source.substring(end).trimStart()
        val nextFirst = next.firstOrNull()
        val isEllipsis = i >= 2 && source.regionMatches(i - 2, "...", 0, ELLIPSIS_LENGTH)
        if (isEllipsis && nextFirst?.isLowerCase() == true) return true
        val token =
            source
                .substring(start, i + 1)
                .trimEnd()
                .substringAfterLast(' ')
                .trimStart { it in OPENING_DELIMITERS }
                .lowercase(Locale.ROOT)
        val isContextAbbreviation =
            (token == "no." && nextFirst?.isDigit() == true) ||
                (token in lowercaseContinuationAbbreviations && nextFirst?.isLowerCase() == true)
        return token in alwaysNonTerminalAbbreviations || isContextAbbreviation
    }
}
