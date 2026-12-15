package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import java.util.Locale

/** Narrates code blocks, inline code, comments, docstrings, diffs, and literal characters with provenance. */
object CodeSpeech {
    private const val TAB_WIDTH = 4

    internal val symbols =
        linkedMapOf(
            "===" to "strictly equal",
            "!==" to "strictly not equal",
            "!=" to "not equal",
            "==" to "equal to",
            "<=" to "less than or equal",
            ">=" to "greater than or equal",
            "++" to "increment",
            "--" to "decrement",
            "&&" to "and",
            "||" to "or",
            "??" to "null coalesce",
            "->" to "arrow",
            "=>" to "arrow",
            "<-" to "left arrow",
            "|>" to "pipe",
            "::" to "double colon",
            "?." to "safe dot",
            "?:" to "elvis",
            "+=" to "plus equals",
            "-=" to "minus equals",
            "*=" to "times equals",
            "/=" to "divide equals",
            "<<" to "left shift",
            ">>" to "right shift",
            "**" to "power",
            "..." to "ellipsis",
            ".." to "range",
            "=" to "equals",
            "+" to "plus",
            "-" to "minus",
            "*" to "asterisk",
            "/" to "slash",
            "." to "dot",
            "," to "comma",
            ";" to "semicolon",
            ":" to "colon",
            "(" to "open parenthesis",
            ")" to "close parenthesis",
            "[" to "open bracket",
            "]" to "close bracket",
            "{" to "open brace",
            "}" to "close brace",
            "\"" to "quote",
            "'" to "single quote",
            "$" to "dollar",
            "\\" to "backslash",
            "<" to "less than",
            ">" to "greater than",
            "!" to "exclamation mark",
            "#" to "hash",
            "_" to "underscore",
            "|" to "vertical bar",
            "&" to "ampersand",
            "%" to "percent",
            "?" to "question mark",
            "`" to "backtick",
            "~" to "tilde",
            "^" to "caret",
            "@" to "at",
        )
    internal val tokens =
        Regex(
            TokenSpeechSummarizer.candidatePattern +
                "|0[xX][0-9A-Fa-f](?:_?[0-9A-Fa-f])*" +
                "|0[bB][01](?:_?[01])*" +
                "|(?<=^|\\s)--[\\p{L}][\\p{L}\\p{N}_-]*" +
                "|[0-9]+(?:_[0-9]+)*(?:\\.[0-9]+(?:_[0-9]+)*)?" +
                "|[\\p{L}_][\\p{L}\\p{N}_]*|" +
                symbols.keys.sortedByDescending(String::length).joinToString("|", transform = Regex::escape) +
                "|[^\\s\\p{Z}]",
        )
    internal val anyChar = Regex("[^\\r\\n]")

    /** Narrates code tokens, comments, docstrings, and indent changes with full source-offset provenance. */
    fun narrate(
        source: String,
        leafId: String,
        languageTag: String?,
        role: SpeechRole,
        context: SpeechContext,
    ): VerbalizedText {
        if (context.voiceLocale.language != "en") return literalText(source, leafId, SpeechLocaleSupport.Literal)
        val builder = NarrationBuilder()
        val state = CodeLineState(builder, leafId, languageTag, role, context)
        if (context.mode == SpeechMode.LiteralCode) {
            narrateLiteralBlock(state, source)
        } else {
            narrateDefaultBlock(state, source)
        }
        return builder.build()
    }

    /** Narrates one pre-lexed full line from a multi-line code block using block-level lexer state. */
    internal fun narrateLexedLine(
        fullLine: String,
        lex: CodeLineLex,
        leafId: String,
        languageTag: String?,
        context: SpeechContext,
    ): VerbalizedText {
        if (context.voiceLocale.language != "en") {
            val trimmed = fullLine.trim()
            val lead = fullLine.indexOf(trimmed).coerceAtLeast(0)
            return if (trimmed.isEmpty()) {
                VerbalizedText("", emptyList(), SpeechLocaleSupport.Literal)
            } else {
                val spanStart = lex.lineStart + lead
                VerbalizedText(
                    trimmed,
                    listOf(
                        SpokenOriginRun(
                            TtsTextRange(0, trimmed.length),
                            listOf(SpeechSourceSpan(leafId, spanStart, spanStart + trimmed.length)),
                            SpeechMappingKind.Identity,
                        ),
                    ),
                    SpeechLocaleSupport.Literal,
                )
            }
        }
        val builder = NarrationBuilder()
        val state = CodeLineState(builder, leafId, languageTag, SpeechRole.CodeBlock, context)
        CodeSegmentNarrator.narrateSegments(state, fullLine, lex.segments, offset = lex.lineStart)
        return builder.build()
    }

    /** Narrates one line in LiteralCode mode starting at [lineOffset] within [leafId]. */
    internal fun narrateLiteralLine(
        line: String,
        leafId: String,
        context: SpeechContext,
        lineOffset: Int = 0,
    ): VerbalizedText {
        if (context.voiceLocale.language != "en") {
            return if (line.isEmpty()) {
                VerbalizedText("", emptyList(), SpeechLocaleSupport.Literal)
            } else {
                VerbalizedText(
                    line,
                    listOf(
                        SpokenOriginRun(
                            TtsTextRange(0, line.length),
                            listOf(SpeechSourceSpan(leafId, lineOffset, lineOffset + line.length)),
                            SpeechMappingKind.Identity,
                        ),
                    ),
                    SpeechLocaleSupport.Literal,
                )
            }
        }
        val builder = NarrationBuilder()
        val state = CodeLineState(builder, leafId, null, SpeechRole.CodeBlock, context)
        CodeSegmentNarrator.narrateLiteralLine(state, line, lineOffset)
        return builder.build()
    }

    /** Returns a concise framing prefix for a code block in Default English mode. */
    internal fun framingCue(languageTag: String?): String {
        val label = CodeBlockLexer.languageLabel(languageTag)
        return if (label != null) "$label code. " else "Code. "
    }

    /** Returns true when indentation changes should be announced for [source] in [languageTag]. */
    internal fun shouldAnnounceIndent(
        source: String,
        languageTag: String?,
    ): Boolean = CodeBlockLexer.shouldAnnounceIndent(source, languageTag)

    /** Computes visual leading indentation width with tabs expanded to [TAB_WIDTH]-column stops. */
    internal fun indentWidth(
        text: String,
        start: Int = 0,
        end: Int = text.length,
    ): Int {
        var width = 0
        var i = start
        while (i < end) {
            when (text[i]) {
                ' ' -> width += 1
                '\t' -> width += TAB_WIDTH - (width % TAB_WIDTH)
                else -> break
            }
            i++
        }
        return width
    }

    /** Narrates exact characters line by line in LiteralCode mode without synthetic Indent announcements. */
    private fun narrateLiteralBlock(
        state: CodeLineState,
        source: String,
    ) {
        var offset = 0
        var prevEmitted = false
        for ((lineIndex, line) in source.split('\n').withIndex()) {
            if (lineIndex > 0) {
                if (prevEmitted) state.builder.add(". ")
                state.builder.add("New line. ")
            }
            prevEmitted = CodeSegmentNarrator.narrateLiteralLine(state, line, offset)
            offset += line.length + 1
        }
    }

    /** Narrates a code block or inline code in Default mode with multi-line lexer awareness. */
    private fun narrateDefaultBlock(
        state: CodeLineState,
        source: String,
    ) {
        val isBlock = state.role == SpeechRole.CodeBlock
        val lexed = if (isBlock) CodeBlockLexer.lexBlock(source, state.languageTag) else emptyList()
        val announceIndent = isBlock && shouldAnnounceIndent(source, state.languageTag)
        var offset = 0
        var indentation = 0
        var prevEmitted = false
        for ((lineIndex, line) in source.split('\n').withIndex()) {
            if (!line.isBlank()) {
                if (prevEmitted) state.builder.add(". ")
                val segments =
                    if (isBlock) {
                        lexed[lineIndex].segments
                    } else {
                        listOf(CodeSegment(CodeSegmentKind.Code, 0, line.length))
                    }
                if (announceIndent && !CodeBlockLexer.isBlockCommentContinuation(segments)) {
                    indentation = emitIndentDelta(state.builder, line, indentation)
                }
                prevEmitted = CodeSegmentNarrator.narrateSegments(state, line, segments, offset)
            }
            offset += line.length + 1
        }
    }

    /** Emits Indent/Dedent announcements when visual indentation changes and returns the new width. */
    private fun emitIndentDelta(
        builder: NarrationBuilder,
        line: String,
        previousIndent: Int,
    ): Int {
        val indent = indentWidth(line)
        if (indent > previousIndent) builder.add("Indent. ")
        if (indent < previousIndent) builder.add("Dedent. ")
        return indent
    }
}

internal class CodeLineState(
    val builder: NarrationBuilder,
    val leafId: String,
    val languageTag: String?,
    val role: SpeechRole,
    val context: SpeechContext,
)

/** Summarizes long opaque tokens (Nostr bech32, UUIDs, hex hashes, JWT/base64) for Default TTS mode. */
internal object TokenSpeechSummarizer {
    private const val NOSTR_SCHEME_LENGTH = 6
    private const val MIN_BECH32_LENGTH = 40
    private const val MIN_HEX_DIGITS = 16
    private const val MIN_BASE64_LENGTH = 24
    private const val BASE64_QUANTUM = 4
    private const val MIN_JWT_PART_LENGTH = 8
    private const val MAX_BASE64_LOWER_RUN = 5
    private const val HEX_PREFIX_CHARS = 4
    private const val TAIL_CHARS = 4

    private const val IDENTIFIER_LEAD = "(?:[a-z]{2,}+(?:[0-9]++[a-z]*+)*+|[a-z](?=[A-Z]))?"
    private const val IDENTIFIER_WORD = "(?:[A-Z][a-z]{2,}+|[AEIOUY][a-z]|[A-Z][aeiouy])(?:[0-9]++[a-z]*+)*+"
    private const val IDENTIFIER_ACRONYM = "[A-Z]++[0-9]++|[A-Z]{2,}s?(?=[A-Z][a-z]|(?![A-Za-z0-9]))"
    private const val CAMEL_IDENTIFIER_BODY = "$IDENTIFIER_LEAD(?:$IDENTIFIER_WORD|$IDENTIFIER_ACRONYM)++"

    /** Regex fragment matching opaque tokens atomically inside prose or code scanners. */
    val candidatePattern: String =
        listOf(
            "(?i:(?:(?<![\\p{L}\\p{N}_])nostr:)?(?:npub|nprofile|note|nevent|naddr|nsec)1" +
                "[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{35,})(?![\\p{L}\\p{N}])",
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![\\p{L}\\p{N}])",
            "0[xX][0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}(?![\\p{L}\\p{N}])",
            "(?=[A-Za-z0-9+/]*[A-Z])(?=[A-Za-z0-9+/]*[a-z])(?=[A-Za-z0-9+/]*[0-9+/])" +
                "(?![A-Za-z0-9+/]*[a-z]{6,})(?!$CAMEL_IDENTIFIER_BODY=)" +
                "(?:[A-Za-z0-9+/]{4}){5,}(?:[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{2}==)(?![\\p{L}\\p{N}=])",
            "(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "(?=[A-Za-z0-9]*[A-Z])(?=[A-Za-z0-9]*[a-z])(?=[A-Za-z0-9]*[0-9])" +
                "(?![A-Za-z0-9]*[a-z]{6,})(?!$CAMEL_IDENTIFIER_BODY(?![\\p{L}\\p{N}]))" +
                "[A-Za-z0-9]{24,}(?![\\p{L}\\p{N}])",
        ).joinToString("|")

    private val nostrBech32Pattern =
        Regex(
            "^(?:nostr:)?(npub|nprofile|note|nevent|naddr|nsec)1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]+$",
            RegexOption.IGNORE_CASE,
        )
    private val uuidPattern =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val prefixedHexPattern = Regex("^0[xX]([0-9a-fA-F]{$MIN_HEX_DIGITS,})$")
    private val bareHexPattern = Regex("^[0-9a-fA-F]{$MIN_HEX_DIGITS,}$")
    private val jwtPattern =
        Regex(
            "^eyJ[A-Za-z0-9_-]{5,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}$",
        )
    private val paddedBase64Pattern = Regex("^[A-Za-z0-9+/]{22,}={1,2}$")
    private val unpaddedBase64Pattern = Regex("^[A-Za-z0-9]{$MIN_BASE64_LENGTH,}$")
    private val camelCaseIdentifierPattern = Regex("^$CAMEL_IDENTIFIER_BODY$")
    private val longLowercaseWord = Regex("[a-z]{${MAX_BASE64_LOWER_RUN + 1},}")

    /** Returns a concise spoken summary for an opaque [token] in Default mode, or null if not opaque. */
    fun summarize(
        token: String,
        context: SpeechContext,
    ): String? {
        if (context.mode == SpeechMode.LiteralCode) return null
        return summarizeNostr(token)
            ?: summarizeUuid(token)
            ?: summarizeHex(token)
            ?: summarizeEncoded(token)
    }

    /** Summarizes a Nostr bech32 entity of at least [MIN_BECH32_LENGTH] characters. */
    private fun summarizeNostr(token: String): String? {
        val bare = if (token.startsWith("nostr:", ignoreCase = true)) token.drop(NOSTR_SCHEME_LENGTH) else token
        val match = if (bare.length >= MIN_BECH32_LENGTH) nostrBech32Pattern.matchEntire(token) else null
        return match?.let { found ->
            val label =
                when (found.groupValues[1].lowercase(Locale.ROOT)) {
                    "npub", "nsec" -> "Nostr key"
                    "nprofile" -> "Nostr profile"
                    "note", "nevent" -> "Nostr event"
                    "naddr" -> "Nostr address"
                    else -> "Nostr token"
                }
            "$label ending in ${spokenChars(bare.takeLast(TAIL_CHARS))}"
        }
    }

    /** Summarizes a canonical 8-4-4-4-12 UUID by its trailing characters. */
    private fun summarizeUuid(token: String): String? =
        if (uuidPattern.matches(token)) {
            "U U I D ending in ${spokenChars(token.takeLast(TAIL_CHARS))}"
        } else {
            null
        }

    /** Summarizes a long hex literal or mixed hex digest without matching all-digit numbers or plain words. */
    private fun summarizeHex(token: String): String? {
        val prefixed = prefixedHexPattern.matchEntire(token)?.groupValues?.get(1)
        val body =
            when {
                prefixed != null -> prefixed
                bareHexPattern.matches(token) && token.any(Char::isDigit) && token.any(Char::isLetter) -> token
                else -> null
            }
        return body?.let {
            "hex ${spokenChars(it.take(HEX_PREFIX_CHARS))} to ${spokenChars(it.takeLast(TAIL_CHARS))}"
        }
    }

    /** Summarizes compact JWTs and high-entropy base64 tokens while sparing camelCase/dotted identifiers. */
    private fun summarizeEncoded(token: String): String? =
        if (jwtPattern.matches(token) || hasBase64Shape(token)) {
            "encoded token"
        } else {
            null
        }

    /** Checks whether [token] has genuine base64 entropy rather than camelCase or identifier structure. */
    private fun hasBase64Shape(token: String): Boolean {
        val isPadded = token.endsWith('=')
        val matchesCharset =
            if (isPadded) {
                token.length >= MIN_BASE64_LENGTH &&
                    token.length % BASE64_QUANTUM == 0 &&
                    paddedBase64Pattern.matches(token)
            } else {
                unpaddedBase64Pattern.matches(token)
            }
        if (!matchesCharset || longLowercaseWord.containsMatchIn(token)) return false
        val body = token.trimEnd('=')
        val hasMixedCase = body.any(Char::isUpperCase) && body.any(Char::isLowerCase)
        val hasEntropyChar = body.any(Char::isDigit) || '+' in body || '/' in body
        return hasMixedCase && hasEntropyChar && !camelCaseIdentifierPattern.matches(body)
    }

    /** Speaks a short alphanumeric tail character by character so digits never fuse into large cardinals. */
    private fun spokenChars(value: String): String = EnglishNumbers.digits(value)
}

data class PreparedEngineChunk(
    val text: String,
    val sentenceId: String,
    val sentenceOrdinal: Int,
    val utteranceOffset: Int,
    val originRuns: List<SpokenOriginRun>,
    val senderPrefix: TtsTextRange?,
    val utterance: PreparedUtterance,
)

sealed interface PreparedChunkingResult {
    data class Chunks(
        val chunks: List<PreparedEngineChunk>,
    ) : PreparedChunkingResult

    data class UnsupportedInput(
        val sentenceId: String,
    ) : PreparedChunkingResult
}

object PreparedEngineChunker {
    fun chunk(
        message: PreparedSpeechMessage,
        maxChunkLength: Int,
    ): PreparedChunkingResult {
        require(maxChunkLength > 0)
        val chunks = mutableListOf<PreparedEngineChunk>()
        for (sentence in message.sentences) {
            val sentenceChunks =
                chunkSentence(sentence, maxChunkLength)
                    ?: return PreparedChunkingResult.UnsupportedInput(sentence.sentenceId)
            chunks += sentenceChunks
        }
        return PreparedChunkingResult.Chunks(chunks)
    }

    private fun chunkSentence(
        sentence: PreparedSentence,
        maxChunkLength: Int,
    ): List<PreparedEngineChunk>? {
        val chunks = mutableListOf<PreparedEngineChunk>()
        val utterance = sentence.utterance
        val text = utterance.engineText
        val boundaries = graphemeBoundaries(text)
        if (boundaries.zipWithNext().any { (a, b) -> b - a > maxChunkLength }) {
            return null
        }
        var start = 0
        while (start < text.length) {
            while (start < text.length && text[start].isWhitespace()) start++
            if (start == text.length) break
            val end = chunkEnd(text, boundaries, start, maxChunkLength)
            check(end > start) { "Validated grapheme boundary must advance" }
            val range = TtsTextRange(start, end)
            val prefix =
                utterance.senderPrefix?.let {
                    if (it.end >
                        start
                    ) {
                        TtsTextRange(0, minOf(it.end, end) - start)
                    } else {
                        null
                    }
                }
            chunks +=
                PreparedEngineChunk(
                    text.substring(start, end),
                    sentence.sentenceId,
                    sentence.ordinal,
                    start,
                    utterance.originRuns.mapNotNull {
                        it.slice(range, start)
                    },
                    prefix,
                    utterance,
                )
            start = end
        }
        return chunks
    }

    private fun chunkEnd(
        text: String,
        boundaries: List<Int>,
        start: Int,
        maxChunkLength: Int,
    ): Int {
        val limit = minOf(text.length, start + maxChunkLength)
        var end = lastBoundaryAtOrBefore(boundaries, limit)
        if (end < text.length) {
            val whitespace =
                (end downTo start + 1).firstOrNull {
                    it < text.length &&
                        text[it].isWhitespace() &&
                        boundaries.binarySearch(it) >= 0
                }
            if (whitespace != null) end = whitespace
        }
        return end
    }

    /** Returns the largest grapheme boundary in [boundaries] at or before [limit]. */
    private fun lastBoundaryAtOrBefore(
        boundaries: List<Int>,
        limit: Int,
    ): Int {
        val found = boundaries.binarySearch(limit)
        if (found >= 0) return boundaries[found]
        val insertionPoint = -(found + 1)
        return boundaries[(insertionPoint - 1).coerceAtLeast(0)]
    }
}

/** UTF-16 boundaries excluding combining marks, emoji modifiers and ZWJ joins. */
internal fun graphemeBoundaries(text: String): List<Int> {
    val result = mutableListOf(0)
    var offset = 0
    var previous = -1
    var regional = 0
    while (offset < text.length) {
        val code = text.codePointAt(offset)
        val isRegional = code in REGIONAL_INDICATORS
        val joined = code == ZERO_WIDTH_JOINER || previous == ZERO_WIDTH_JOINER
        val pairedRegional = isRegional && regional % 2 == 1
        val continuation = extendsGrapheme(code) || joined || pairedRegional
        if (offset > 0 && !continuation) {
            result += offset
        }
        regional = if (isRegional) regional + 1 else 0
        previous = code
        offset += Character.charCount(code)
    }
    if (result.last() != text.length) result += text.length
    return result
}

private const val ZERO_WIDTH_JOINER = 0x200D
private val REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

// These are Unicode's fixed variation-selector and emoji-modifier ranges.
@Suppress("MagicNumber")
private fun extendsGrapheme(code: Int): Boolean {
    val combining =
        when (Character.getType(code)) {
            Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt(),
            -> true
            else -> false
        }
    val variation = code in 0xFE00..0xFE0F || code in 0xE0100..0xE01EF
    return combining || variation || code in 0x1F3FB..0x1F3FF
}
