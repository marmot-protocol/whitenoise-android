package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import java.text.BreakIterator
import java.util.Locale

/** Renders lexed code segments, comments, docstrings, diffs, and tokens into spoken phrases with provenance. */
internal object CodeSegmentNarrator {
    private val wordPattern = Regex("[^\\s\\p{Z}]+")
    private val hunkLinePattern = Regex("\\+(\\d+)")

    /** Spells every non-newline character on [line] for LiteralCode mode. */
    fun narrateLiteralLine(
        state: CodeLineState,
        line: String,
        offset: Int,
    ): Boolean = narrateMatches(state, line, CodeSpeech.anyChar.findAll(line).toList(), offset, trimSemi = false)

    /** Narrates all lexed [segments] of [line] in source order with natural connectors. */
    fun narrateSegments(
        state: CodeLineState,
        line: String,
        segments: List<CodeSegment>,
        offset: Int,
    ): Boolean {
        val lastCodeIndex = segments.indexOfLast { it.kind == CodeSegmentKind.Code }
        val absorbedSemiIndex = absorbedTrailingSemicolonIndex(line, segments, lastCodeIndex, state.role)
        var emitted = false
        var afterMarker = false
        var afterDiffOrShebang = false
        for ((index, seg) in segments.withIndex()) {
            if (index != absorbedSemiIndex) {
                val isTrimmedCode =
                    seg.kind == CodeSegmentKind.Code &&
                        state.role == SpeechRole.CodeBlock &&
                        index == lastCodeIndex
                val trailingSemi =
                    if (absorbedSemiIndex == index + 1) {
                        trailingSemicolonSpan(line, segments[absorbedSemiIndex], state.leafId, offset)
                    } else {
                        null
                    }
                val didEmit =
                    emitSegment(
                        state = state,
                        line = line,
                        seg = seg,
                        offset = offset,
                        flags = SegmentFlags(emitted, afterMarker, afterDiffOrShebang, isTrimmedCode, trailingSemi),
                    )
                emitted = emitted || didEmit
                afterMarker = seg.kind == CodeSegmentKind.CommentMarker || seg.kind == CodeSegmentKind.DocstringMarker
                afterDiffOrShebang = seg.kind == CodeSegmentKind.DiffPrefix || seg.kind == CodeSegmentKind.Shebang
            }
        }
        return emitted
    }

    /** Emits one lexed [seg] with the appropriate connector and provenance mapping. */
    private fun emitSegment(
        state: CodeLineState,
        line: String,
        seg: CodeSegment,
        offset: Int,
        flags: SegmentFlags,
    ): Boolean =
        when (seg.kind) {
            CodeSegmentKind.Code -> emitCodeSegment(state, line, seg, offset, flags)
            CodeSegmentKind.CommentMarker, CodeSegmentKind.DocstringMarker -> emitMarker(state, seg, offset, flags)
            CodeSegmentKind.CommentBody, CodeSegmentKind.DocstringBody ->
                emitNaturalBody(state, line, seg, offset, flags)
            CodeSegmentKind.ProseString -> emitProseString(state, line, seg, offset, flags)
            CodeSegmentKind.Shebang, CodeSegmentKind.DiffPrefix -> emitPrefix(state, seg, offset, flags.emitted)
            CodeSegmentKind.DiffHunk -> emitDiffHunk(state, line, seg, offset, flags.emitted)
        }

    /** Emits a tokenized code segment, trimming a trailing statement semicolon when appropriate. */
    private fun emitCodeSegment(
        state: CodeLineState,
        line: String,
        seg: CodeSegment,
        offset: Int,
        flags: SegmentFlags,
    ): Boolean {
        val slice = line.substring(seg.start, seg.end)
        val matches = CodeSpeech.tokens.findAll(slice).toList()
        if (matches.isEmpty()) return false
        if (flags.emitted) state.builder.add(if (flags.afterDiffOrShebang) ", " else " ")
        return narrateMatches(state, slice, matches, offset + seg.start, trimSemi = flags.trimTrailingSemi)
    }

    /** Emits a comment or docstring marker (preserving any closing delimiter provenance on the same line). */
    private fun emitMarker(
        state: CodeLineState,
        seg: CodeSegment,
        offset: Int,
        flags: SegmentFlags,
    ): Boolean {
        if (flags.emitted) state.builder.add(". ")
        val spans =
            buildList {
                add(SpeechSourceSpan(state.leafId, offset + seg.start, offset + seg.end))
                if (seg.closeEnd > seg.closeStart) {
                    add(SpeechSourceSpan(state.leafId, offset + seg.closeStart, offset + seg.closeEnd))
                }
            }
        state.builder.add(seg.label ?: "comment", spans, SpeechMappingKind.Replacement)
        return true
    }

    /** Emits natural-language comment or docstring body words as Identity spans. */
    private fun emitNaturalBody(
        state: CodeLineState,
        line: String,
        seg: CodeSegment,
        offset: Int,
        flags: SegmentFlags,
    ): Boolean {
        val words = wordPattern.findAll(line.substring(seg.start, seg.end)).toList()
        if (words.isEmpty()) return false
        for ((index, word) in words.withIndex()) {
            val separator =
                when {
                    index == 0 && flags.afterMarker -> ", "
                    index == 0 && flags.emitted -> " "
                    index > 0 -> " "
                    else -> ""
                }
            state.builder.add(separator)
            val wordSpan =
                SpeechSourceSpan(
                    state.leafId,
                    offset + seg.start + word.range.first,
                    offset + seg.start + word.range.last + 1,
                )
            val attachClose = index == words.lastIndex && seg.closeEnd > seg.closeStart
            if (attachClose) {
                val closeSpan = SpeechSourceSpan(state.leafId, offset + seg.closeStart, offset + seg.closeEnd)
                state.builder.add(word.value, listOf(wordSpan, closeSpan), SpeechMappingKind.Replacement)
            } else {
                state.builder.add(word.value, listOf(wordSpan), SpeechMappingKind.Identity)
            }
        }
        return true
    }

    /** Emits a quoted natural-prose string literal without spelling commas or exclamation marks. */
    private fun emitProseString(
        state: CodeLineState,
        line: String,
        seg: CodeSegment,
        offset: Int,
        flags: SegmentFlags,
    ): Boolean {
        if (flags.emitted) state.builder.add(" ")
        val openSpan = SpeechSourceSpan(state.leafId, offset + seg.start, offset + seg.start + 1)
        val closeSpan = SpeechSourceSpan(state.leafId, offset + seg.end - 1, offset + seg.end)
        val quoteSpans = listOfNotNull(openSpan, closeSpan, flags.absorbedSemiSpan)
        state.builder.add("quote", quoteSpans, SpeechMappingKind.Replacement)
        val innerStart = seg.start + 1
        val innerEnd = seg.end - 1
        val words = wordPattern.findAll(line.substring(innerStart, innerEnd)).toList()
        for ((index, word) in words.withIndex()) {
            state.builder.add(if (index == 0) ", " else " ")
            val summary = TokenSpeechSummarizer.summarize(word.value, state.context)
            val span =
                SpeechSourceSpan(
                    state.leafId,
                    offset + innerStart + word.range.first,
                    offset + innerStart + word.range.last + 1,
                )
            state.builder.add(
                summary ?: word.value,
                listOf(span),
                if (summary != null) SpeechMappingKind.Replacement else SpeechMappingKind.Identity,
            )
        }
        return true
    }

    /** Emits a shebang or diff line prefix label (`shebang`, `old file`, `new file`, `added`, `removed`). */
    private fun emitPrefix(
        state: CodeLineState,
        seg: CodeSegment,
        offset: Int,
        priorEmitted: Boolean,
    ): Boolean {
        if (priorEmitted) state.builder.add(". ")
        val span = SpeechSourceSpan(state.leafId, offset + seg.start, offset + seg.end)
        state.builder.add(seg.label ?: "line", listOf(span), SpeechMappingKind.Replacement)
        return true
    }

    /** Emits a concise spoken summary for a unified diff hunk header (`@@ -a,b +c,d @@`). */
    private fun emitDiffHunk(
        state: CodeLineState,
        line: String,
        seg: CodeSegment,
        offset: Int,
        priorEmitted: Boolean,
    ): Boolean {
        if (priorEmitted) state.builder.add(". ")
        val hunkText = line.substring(seg.start, seg.end)
        val newLine =
            hunkLinePattern
                .find(hunkText)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull()
        val spoken =
            if (newLine != null) {
                "hunk, line ${EnglishNumbers.cardinal(newLine)}"
            } else {
                "diff hunk"
            }
        val span = SpeechSourceSpan(state.leafId, offset + seg.start, offset + seg.end)
        state.builder.add(spoken, listOf(span), SpeechMappingKind.Replacement)
        return true
    }

    /** Emits matched code tokens, optionally absorbing a trailing statement semicolon. */
    private fun narrateMatches(
        state: CodeLineState,
        slice: String,
        matches: List<MatchResult>,
        offset: Int,
        trimSemi: Boolean,
    ): Boolean {
        val lastIndex = matches.lastIndex
        val dropLastSemi = trimSemi && lastIndex > 0 && matches[lastIndex].value == ";"
        val emitEnd = if (dropLastSemi) lastIndex - 1 else lastIndex
        var emitted = false
        for (index in 0..emitEnd) {
            val match = matches[index]
            if (emitted) state.builder.add(" ")
            val text = CodeTokenWords.speak(match.value, state.context)
            val spans =
                if (dropLastSemi && index == emitEnd) {
                    semicolonAbsorbedSpans(state.leafId, slice, offset, match, matches[lastIndex])
                } else {
                    listOf(SpeechSourceSpan(state.leafId, offset + match.range.first, offset + match.range.last + 1))
                }
            state.builder.add(text, spans, SpeechMappingKind.Replacement)
            emitted = true
        }
        return emitted
    }

    /** Attaches a suppressed trailing semicolon's provenance without spanning non-single-space gaps. */
    private fun semicolonAbsorbedSpans(
        leafId: String,
        slice: String,
        offset: Int,
        token: MatchResult,
        semicolon: MatchResult,
    ): List<SpeechSourceSpan> {
        val tokenEnd = token.range.last + 1
        val semiStart = semicolon.range.first
        val semiEnd = semicolon.range.last + 1
        val contiguous = semiStart == tokenEnd || (semiStart == tokenEnd + 1 && slice[tokenEnd] == ' ')
        return if (contiguous) {
            listOf(SpeechSourceSpan(leafId, offset + token.range.first, offset + semiEnd))
        } else {
            listOf(
                SpeechSourceSpan(leafId, offset + token.range.first, offset + tokenEnd),
                SpeechSourceSpan(leafId, offset + semiStart, offset + semiEnd),
            )
        }
    }
}

private object CodeTokenWords {
    private val camelLowerUpper = Regex("([a-z])([A-Z])")
    private val camelUpperWord = Regex("([A-Z])([A-Z](?:[a-rt-z]|s[a-z]))")
    private val letterDigit = Regex("([\\p{L}])([0-9])")
    private val digitLetter = Regex("([0-9])([\\p{L}])")
    private val underscoreOrSpace = Regex("[_\\s]+")
    private val flagSeparator = Regex("[-_]+")

    /** Converts a single code token into its spoken English phrase. */
    fun speak(
        token: String,
        context: SpeechContext,
    ): String {
        val opaque = TokenSpeechSummarizer.summarize(token, context)
        return when {
            opaque != null -> opaque
            token.startsWith("--") && token.length > 2 ->
                "dash dash ${splitIdentifier(token.drop(2).replace(flagSeparator, " "))}"
            token.startsWith("0x", ignoreCase = true) -> "hex ${EnglishNumbers.digits(token.drop(2).replace("_", ""))}"
            token.startsWith("0b", ignoreCase = true) ->
                "binary ${EnglishNumbers.digits(token.drop(2).replace("_", ""))}"
            token.first().isDigit() ->
                EnglishNumbers.number(token.replace("_", ""), context.copy(sourceFormatLocale = Locale.US)) ?: token
            token == "\t" -> "tab"
            token.all(Char::isWhitespace) -> "space"
            token in CodeSpeech.symbols -> CodeSpeech.symbols.getValue(token)
            else -> splitIdentifier(token)
        }
    }

    /** Splits camelCase, digit boundaries, and underscores while keeping plural acronyms like `URLs` intact. */
    private fun splitIdentifier(token: String): String =
        token
            .replace(camelLowerUpper, "$1 $2")
            .replace(camelUpperWord, "$1 $2")
            .replace(letterDigit, "$1 $2")
            .replace(digitLetter, "$1 $2")
            .replace(underscoreOrSpace, " ")
            .trim()
            .ifEmpty { "underscore" }
}

private data class SegmentFlags(
    val emitted: Boolean,
    val afterMarker: Boolean,
    val afterDiffOrShebang: Boolean,
    val trimTrailingSemi: Boolean,
    val absorbedSemiSpan: SpeechSourceSpan? = null,
)

/** Returns the index of a standalone trailing `;` segment immediately following a prose string in a code block. */
private fun absorbedTrailingSemicolonIndex(
    line: String,
    segments: List<CodeSegment>,
    lastCodeIndex: Int,
    role: SpeechRole,
): Int {
    val canAbsorb =
        role == SpeechRole.CodeBlock &&
            lastCodeIndex > 0 &&
            segments[lastCodeIndex - 1].kind == CodeSegmentKind.ProseString
    val semiSeg = if (canAbsorb) segments[lastCodeIndex] else null
    return if (semiSeg != null && line.substring(semiSeg.start, semiSeg.end).trim() == ";") lastCodeIndex else -1
}

/** Builds a source span targeting the exact `;` character inside [semiSeg]. */
private fun trailingSemicolonSpan(
    line: String,
    semiSeg: CodeSegment,
    leafId: String,
    offset: Int,
): SpeechSourceSpan {
    val semiPos = line.indexOf(';', semiSeg.start).coerceAtLeast(semiSeg.start)
    return SpeechSourceSpan(leafId, offset + semiPos, offset + semiPos + 1)
}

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
