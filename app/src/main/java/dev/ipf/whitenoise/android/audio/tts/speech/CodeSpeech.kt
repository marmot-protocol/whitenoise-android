package dev.ipf.whitenoise.android.audio.tts.speech

import java.util.Locale

object CodeSpeech {
    private const val TAB_WIDTH = 4

    private val symbols =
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
    private val tokens =
        Regex(
            "0[xX][0-9A-Fa-f]+|0[bB][01]+|[0-9]+(?:\\.[0-9]+)?|[\\p{L}_][\\p{L}\\p{N}_]*|" +
                symbols.keys.sortedByDescending(String::length).joinToString("|", transform = Regex::escape) +
                "|[^\\s\\p{Z}]",
        )

    private val anyChar = Regex("[^\\r\\n]")
    private val camelLowerUpper = Regex("([a-z])([A-Z])")
    private val camelUpperWord = Regex("([A-Z])([A-Z][a-z])")
    private val letterDigit = Regex("([\\p{L}])([0-9])")
    private val digitLetter = Regex("([0-9])([\\p{L}])")
    private val underscoreOrSpace = Regex("[_\\s]+")
    private val commentWord = Regex("[^\\s\\p{Z}]+")

    private class LineState(
        val builder: NarrationBuilder,
        val leafId: String,
        val languageTag: String?,
        val role: SpeechRole,
        val context: SpeechContext,
    )

    /** Narrates code tokens, comments, and indent changes with full source-offset provenance. */
    fun narrate(
        source: String,
        leafId: String,
        languageTag: String?,
        role: SpeechRole,
        context: SpeechContext,
    ): VerbalizedText {
        if (context.voiceLocale.language != "en") return literalText(source, leafId, SpeechLocaleSupport.Literal)
        val state = LineState(NarrationBuilder(), leafId, languageTag, role, context)
        var offset = 0
        var indentation = 0
        var prevEmittedTokens = false
        for ((lineIndex, line) in source.split('\n').withIndex()) {
            val isBlank = line.isBlank()
            if (context.mode == SpeechMode.LiteralCode) {
                if (lineIndex > 0) {
                    if (prevEmittedTokens) state.builder.add(". ")
                    state.builder.add("New line. ")
                }
                if (!isBlank) indentation = emitIndentDelta(state.builder, line, indentation)
                prevEmittedTokens = narrateLine(state, line, offset)
            } else if (!isBlank) {
                if (prevEmittedTokens) state.builder.add(". ")
                indentation = emitIndentDelta(state.builder, line, indentation)
                prevEmittedTokens = narrateLine(state, line, offset)
            }
            offset += line.length + 1
        }
        return state.builder.build()
    }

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

    /** Narrates a single code line in literal or default mode, separating trailing comments. */
    private fun narrateLine(
        state: LineState,
        line: String,
        offset: Int,
    ): Boolean {
        if (state.context.mode == SpeechMode.LiteralCode) {
            return narrateMatches(state, line, anyChar.findAll(line).toList(), offset)
        }
        val comment =
            if (state.role == SpeechRole.CodeBlock) {
                CodeCommentScanner.findLineComment(line, state.languageTag)
            } else {
                null
            }
        val codeEnd = comment?.markerStart ?: line.length
        val matches = tokens.findAll(line.substring(0, codeEnd)).toList()
        val hadCode = narrateMatches(state, line, matches, offset)
        if (comment != null) {
            if (hadCode) state.builder.add(". ")
            narrateComment(state, line, comment, offset)
        }
        return hadCode || comment != null
    }

    /** Emits matched tokens while absorbing trailing statement semicolons in Default CodeBlock mode. */
    private fun narrateMatches(
        state: LineState,
        line: String,
        matches: List<MatchResult>,
        offset: Int,
    ): Boolean {
        val lastIndex = matches.lastIndex
        val trimTrailingSemicolon =
            state.context.mode != SpeechMode.LiteralCode && state.role == SpeechRole.CodeBlock
        val dropLastSemicolon = trimTrailingSemicolon && lastIndex > 0 && matches[lastIndex].value == ";"
        val emitEnd = if (dropLastSemicolon) lastIndex - 1 else lastIndex
        var emitted = false
        for (index in 0..emitEnd) {
            val match = matches[index]
            if (emitted) state.builder.add(" ")
            val text = tokenWords(match.value, state.context)
            val spans =
                if (dropLastSemicolon && index == emitEnd) {
                    semicolonAbsorbedSpans(state.leafId, line, offset, match, matches[lastIndex])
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
        line: String,
        offset: Int,
        token: MatchResult,
        semicolon: MatchResult,
    ): List<SpeechSourceSpan> {
        val tokenEnd = token.range.last + 1
        val semiStart = semicolon.range.first
        val semiEnd = semicolon.range.last + 1
        val contiguous =
            semiStart == tokenEnd || (semiStart == tokenEnd + 1 && line[tokenEnd] == ' ')
        return if (contiguous) {
            listOf(SpeechSourceSpan(leafId, offset + token.range.first, offset + semiEnd))
        } else {
            listOf(
                SpeechSourceSpan(leafId, offset + token.range.first, offset + tokenEnd),
                SpeechSourceSpan(leafId, offset + semiStart, offset + semiEnd),
            )
        }
    }

    /** Narrates a detected line or trailing block comment while preserving marker and closing provenance. */
    private fun narrateComment(
        state: LineState,
        line: String,
        comment: LineComment,
        offset: Int,
    ) {
        val markerSpans =
            buildList {
                add(SpeechSourceSpan(state.leafId, offset + comment.markerStart, offset + comment.markerEnd))
                if (comment.closeEnd > comment.closeStart) {
                    add(SpeechSourceSpan(state.leafId, offset + comment.closeStart, offset + comment.closeEnd))
                }
            }
        state.builder.add("comment", markerSpans, SpeechMappingKind.Replacement)
        val body = line.substring(comment.bodyStart, comment.bodyEnd)
        var first = true
        for (word in commentWord.findAll(body)) {
            state.builder.add(if (first) ", " else " ")
            first = false
            state.builder.add(
                word.value,
                listOf(
                    SpeechSourceSpan(
                        state.leafId,
                        offset + comment.bodyStart + word.range.first,
                        offset + comment.bodyStart + word.range.last + 1,
                    ),
                ),
                SpeechMappingKind.Identity,
            )
        }
    }

    private fun tokenWords(
        token: String,
        context: SpeechContext,
    ): String =
        when {
            token.startsWith("0x", ignoreCase = true) -> "hex ${EnglishNumbers.digits(token.drop(2))}"
            token.startsWith("0b", ignoreCase = true) -> "binary ${EnglishNumbers.digits(token.drop(2))}"
            token.first().isDigit() ->
                EnglishNumbers.number(token, context.copy(sourceFormatLocale = Locale.US))
                    ?: token
            token == "\t" -> "tab"
            token.all(Char::isWhitespace) -> "space"
            token in symbols -> symbols.getValue(token)
            else -> splitIdentifier(token)
        }

    /** Splits camelCase, digit boundaries, and underscores into natural spoken identifier words. */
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

internal data class LineComment(
    val markerStart: Int,
    val markerEnd: Int,
    val bodyStart: Int,
    val bodyEnd: Int,
    val closeStart: Int = bodyEnd,
    val closeEnd: Int = bodyEnd,
)

private object CodeCommentScanner {
    private val noSlashCommentLanguages =
        setOf("py", "python", "python3", "sh", "bash", "zsh", "fish", "rb", "ruby", "yaml", "yml", "toml", "make")
    private val rawBacktickLanguages = setOf("go", "golang", "sql")

    /** Finds the first trailing comment outside string/template/char literals on [line]. */
    fun findLineComment(
        line: String,
        languageTag: String?,
    ): LineComment? {
        val lang = languageTag?.lowercase(Locale.ROOT)
        val allowSlash = lang !in noSlashCommentLanguages
        val rawBacktick = lang in rawBacktickLanguages
        var quoteChar: Char? = null
        var found: LineComment? = null
        var i = 0
        while (i < line.length && found == null) {
            val c = line[i]
            if (quoteChar != null) {
                val (nextQuote, step) = stepInsideQuote(line, i, quoteChar, rawBacktick)
                quoteChar = nextQuote
                i += step
            } else if (startsQuote(line, i)) {
                quoteChar = c
                i++
            } else if (line.startsWith("/*", i)) {
                val close = line.indexOf("*/", i + 2)
                found = trailingBlockComment(line, i, close)
                i = if (close >= 0) close + 2 else i + 1
            } else {
                found = lineCommentAt(line, i, allowSlash)
                i++
            }
        }
        return found
    }

    private fun startsQuote(
        line: String,
        index: Int,
    ): Boolean =
        when (line[index]) {
            '"', '`' -> true
            '\'' -> hasClosingSingleQuote(line, index)
            else -> false
        }

    private fun stepInsideQuote(
        line: String,
        index: Int,
        quoteChar: Char,
        rawBacktick: Boolean,
    ): Pair<Char?, Int> {
        val allowsEscape = quoteChar != '`' || !rawBacktick
        return when {
            line[index] == '\\' && allowsEscape && index + 1 < line.length -> quoteChar to 2
            line[index] == quoteChar -> null to 1
            else -> quoteChar to 1
        }
    }

    private fun trailingBlockComment(
        line: String,
        start: Int,
        close: Int,
    ): LineComment? {
        if (close < 0 || !line.substring(close + 2).isBlank()) return null
        val markerLen = if (line.startsWith("/**", start) && close >= start + 3) 3 else 2
        return LineComment(start, start + markerLen, start + markerLen, close, close, close + 2)
    }

    private fun lineCommentAt(
        line: String,
        index: Int,
        allowSlash: Boolean,
    ): LineComment? =
        when {
            allowSlash && line.startsWith("//", index) && isSlashCommentStart(line, index) -> {
                val markerLen = if (line.startsWith("///", index) || line.startsWith("//!", index)) 3 else 2
                LineComment(index, index + markerLen, index + markerLen, line.length)
            }
            line[index] == '#' && isHashComment(line, index) ->
                LineComment(index, index + 1, index + 1, line.length)
            else -> null
        }

    private fun hasClosingSingleQuote(
        line: String,
        start: Int,
    ): Boolean {
        val prev = line.getOrNull(start - 1)
        if (prev != null && (prev.isDigit() || prev in "<&")) return false
        var i = start + 1
        var matched = false
        while (i < line.length && !matched) {
            if (line[i] == '\\') {
                i += 2
            } else if (line[i] == '\'') {
                matched = true
            } else {
                i++
            }
        }
        return matched
    }

    private fun isSlashCommentStart(
        line: String,
        slashIndex: Int,
    ): Boolean {
        val precededOk = slashIndex == 0 || line[slashIndex - 1].isWhitespace() || line[slashIndex - 1] in ";,)}]"
        val after = slashIndex + 2
        val followedOk = after == line.length || line[after].isWhitespace() || line[after] in "/!"
        return precededOk && followedOk
    }

    private fun isHashComment(
        line: String,
        hashIndex: Int,
    ): Boolean {
        val precededBySpaceOrStart = hashIndex == 0 || line[hashIndex - 1].isWhitespace()
        val followedBySpaceOrEnd = hashIndex + 1 == line.length || line[hashIndex + 1].isWhitespace()
        return precededBySpaceOrStart && followedBySpaceOrEnd
    }
}
