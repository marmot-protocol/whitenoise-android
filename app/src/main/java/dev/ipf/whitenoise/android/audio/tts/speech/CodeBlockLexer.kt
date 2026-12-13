package dev.ipf.whitenoise.android.audio.tts.speech

import java.util.Locale

/** Multi-line stateful lexer for fenced code blocks, comments, docstrings, templates, and diffs. */
internal object CodeBlockLexer {
    private val indentSignificantLanguages =
        setOf(
            "py",
            "python",
            "python3",
            "yaml",
            "yml",
            "nim",
            "haskell",
            "hs",
            "coffee",
            "coffeescript",
            "pug",
            "jade",
            "sass",
            "make",
            "makefile",
            "fsharp",
            "fs",
            "ocaml",
        )
    private val languageLabels =
        mapOf(
            "kt" to "Kotlin",
            "kotlin" to "Kotlin",
            "py" to "Python",
            "python" to "Python",
            "python3" to "Python",
            "js" to "JavaScript",
            "javascript" to "JavaScript",
            "jsx" to "JavaScript",
            "ts" to "TypeScript",
            "typescript" to "TypeScript",
            "tsx" to "TypeScript",
            "rs" to "Rust",
            "rust" to "Rust",
            "go" to "Go",
            "golang" to "Go",
            "sh" to "Shell",
            "bash" to "Bash",
            "zsh" to "Shell",
            "fish" to "Shell",
            "shell" to "Shell",
            "sql" to "SQL",
            "postgres" to "SQL",
            "postgresql" to "SQL",
            "sqlite" to "SQL",
            "mysql" to "SQL",
            "java" to "Java",
            "c" to "C",
            "cpp" to "C plus plus",
            "c++" to "C plus plus",
            "cc" to "C plus plus",
            "cxx" to "C plus plus",
            "cs" to "C sharp",
            "csharp" to "C sharp",
            "c#" to "C sharp",
            "rb" to "Ruby",
            "ruby" to "Ruby",
            "swift" to "Swift",
            "json" to "JSON",
            "yaml" to "YAML",
            "yml" to "YAML",
            "toml" to "TOML",
            "xml" to "XML",
            "html" to "HTML",
            "css" to "CSS",
            "scss" to "CSS",
            "diff" to "Diff",
            "patch" to "Diff",
            "lua" to "Lua",
            "hs" to "Haskell",
            "haskell" to "Haskell",
            "md" to "Markdown",
            "markdown" to "Markdown",
        )
    private val simpleLanguageTag = Regex("^[a-zA-Z][a-zA-Z0-9_-]{0,19}$")
    private val proseLiteralAllowed = Regex("^[\\p{L}\\p{N} ,.!?;:'\"\\-()]+$")
    private val digitHyphenDigit = Regex("[0-9]-[0-9]")

    /** Lexes every line of [source] in a single pass while carrying block comment, docstring, and template state. */
    fun lexBlock(
        source: String,
        languageTag: String?,
    ): List<CodeLineLex> {
        val scanner = BlockScanner(languageTag, lastBlockCommentClose = source.lastIndexOf("*/"))
        val lines = source.split('\n')
        val result = ArrayList<CodeLineLex>(lines.size)
        var offset = 0
        for ((index, line) in lines.withIndex()) {
            result += scanner.lexLine(line, index, offset)
            offset += line.length + 1
        }
        return result
    }

    /** Returns a spoken language label for [languageTag], or null when untagged or non-verbal. */
    fun languageLabel(languageTag: String?): String? {
        val trimmed = languageTag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = trimmed.lowercase(Locale.ROOT)
        return languageLabels[lower]
            ?: if (simpleLanguageTag.matches(trimmed)) {
                trimmed.replaceFirstChar { it.uppercaseChar() }
            } else {
                null
            }
    }

    /** Returns true when indentation deltas convey structure (indent-significant or brace-free blocks). */
    fun shouldAnnounceIndent(
        source: String,
        languageTag: String?,
    ): Boolean {
        val lang = languageTag?.trim()?.lowercase(Locale.ROOT)
        val hasBraces = '{' in source || '}' in source
        return lang in indentSignificantLanguages || !hasBraces
    }

    /** Returns true when quoted string [content] is natural prose rather than code, paths, dates, or money. */
    fun isNaturalProseLiteral(content: String): Boolean {
        if (content.isEmpty() || !content.any(Char::isLetter)) return false
        return proseLiteralAllowed.matches(content) && !digitHyphenDigit.containsMatchIn(content)
    }

    /** Returns true when [segments] are solely multi-line block-comment continuation or closing markers. */
    fun isBlockCommentContinuation(segments: List<CodeSegment>): Boolean =
        segments.isNotEmpty() &&
            segments.all { seg ->
                seg.kind == CodeSegmentKind.CommentBody ||
                    (seg.kind == CodeSegmentKind.CommentMarker && seg.label == "end comment")
            }
}

internal enum class CodeSegmentKind {
    Code,
    CommentMarker,
    CommentBody,
    DocstringMarker,
    DocstringBody,
    ProseString,
    Shebang,
    DiffPrefix,
    DiffHunk,
}

internal data class CodeSegment(
    val kind: CodeSegmentKind,
    val start: Int,
    val end: Int,
    val label: String? = null,
    val closeStart: Int = end,
    val closeEnd: Int = end,
)

internal data class CodeLineLex(
    val lineStart: Int,
    val lineEnd: Int,
    val segments: List<CodeSegment>,
)

private enum class CodeLexerState {
    Normal,
    BlockComment,
    TripleDouble,
    TripleSingle,
    Template,
    RawTripleDouble,
}

private class BlockScanner(
    languageTag: String?,
    private val lastBlockCommentClose: Int,
) {
    private val lang = languageTag?.trim()?.lowercase(Locale.ROOT)
    private val allowSlashLine = lang !in CodeSyntaxRules.noSlashLineCommentLanguages
    private val allowBlockComment = lang !in CodeSyntaxRules.noBlockCommentLanguages
    private val allowHash = lang == null || lang in CodeSyntaxRules.hashCommentLanguages
    private val allowDash = lang in CodeSyntaxRules.dashCommentLanguages
    private val rawBacktick = lang in CodeSyntaxRules.rawBacktickLanguages
    private val isDiff = lang in CodeSyntaxRules.diffLanguages
    private val isPython = lang in CodeSyntaxRules.pythonLanguages
    private var state = CodeLexerState.Normal
    private var currentLineStart = 0

    /** Lexes a single line starting at [lineStart], updating multi-line lexer state as it goes. */
    fun lexLine(
        line: String,
        lineIndex: Int,
        lineStart: Int,
    ): CodeLineLex {
        currentLineStart = lineStart
        val segments = mutableListOf<CodeSegment>()
        when {
            isDiff && CodeSyntaxRules.tryDiffLine(line, segments) -> Unit
            state == CodeLexerState.BlockComment -> scanBlockComment(line, 0, segments)
            state == CodeLexerState.TripleDouble -> scanTripleQuote(line, 0, TRIPLE_DOUBLE, segments)
            state == CodeLexerState.TripleSingle -> scanTripleQuote(line, 0, TRIPLE_SINGLE, segments)
            state == CodeLexerState.Template || state == CodeLexerState.RawTripleDouble ->
                scanTemplate(line, 0, segments)
            CodeSyntaxRules.isShebangLine(line, lineIndex) -> {
                segments += CodeSegment(CodeSegmentKind.Shebang, 0, SHEBANG_LENGTH, label = "shebang")
                if (line.length > SHEBANG_LENGTH) {
                    segments += CodeSegment(CodeSegmentKind.Code, SHEBANG_LENGTH, line.length)
                }
            }
            else -> scanNormal(line, 0, segments)
        }
        return CodeLineLex(lineStart, lineStart + line.length, segments)
    }

    /** Scans normal code starting at [startIndex], emitting code, comments, strings, docstrings, and templates. */
    private fun scanNormal(
        line: String,
        startIndex: Int,
        segments: MutableList<CodeSegment>,
    ) {
        var codeStart = startIndex
        var i = startIndex
        while (i < line.length) {
            val next =
                tryTripleQuoteOpen(line, i, codeStart, segments)
                    ?: tryBlockCommentOpen(line, i, codeStart, segments)
                    ?: tryLineComment(line, i, codeStart, segments)
                    ?: tryQuoteOrTemplate(line, i, codeStart, segments)
            if (next != null) {
                i = next
                codeStart = next
            } else {
                i++
            }
        }
        if (codeStart < line.length) {
            segments += CodeSegment(CodeSegmentKind.Code, codeStart, line.length)
        }
    }

    /** Handles `/* ... */` and `/** ... */` block comment openings, ignoring unterminated shell globs. */
    private fun tryBlockCommentOpen(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int? {
        val opensBlock = allowBlockComment && line.startsWith("/*", index)
        val close = if (opensBlock) line.indexOf("*/", index + BLOCK_MARKER_LEN) else -1
        val closesLater = !isDiff && currentLineStart + index + BLOCK_MARKER_LEN <= lastBlockCommentClose
        if (!opensBlock || (close < 0 && !closesLater)) return null
        if (codeStart < index) segments += CodeSegment(CodeSegmentKind.Code, codeStart, index)
        if (close < 0) state = CodeLexerState.BlockComment
        return appendOpenedBlockComment(line, index, close, segments)
    }

    /** Handles Python docstrings and non-Python `"""..."""` raw strings, both single-line and multi-line. */
    private fun tryTripleQuoteOpen(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int? {
        val rawTripleEnd =
            if (!isPython && line.startsWith(TRIPLE_DOUBLE, index)) {
                val close = line.indexOf(TRIPLE_DOUBLE, index + TRIPLE_QUOTE_LEN)
                if (close < 0) state = CodeLexerState.RawTripleDouble
                val end = if (close >= 0) close + TRIPLE_QUOTE_LEN else line.length
                segments += CodeSegment(CodeSegmentKind.Code, codeStart, end)
                end
            } else {
                null
            }
        val delim =
            when {
                rawTripleEnd != null || !isPython -> null
                line.startsWith(TRIPLE_DOUBLE, index) -> TRIPLE_DOUBLE
                line.startsWith(TRIPLE_SINGLE, index) -> TRIPLE_SINGLE
                else -> null
            }
        return rawTripleEnd ?: delim?.let {
            val close = appendOpenedDocstring(line, index, codeStart, it, segments)
            if (close < 0) {
                state = if (it == TRIPLE_DOUBLE) CodeLexerState.TripleDouble else CodeLexerState.TripleSingle
                line.length
            } else {
                close + TRIPLE_QUOTE_LEN
            }
        }
    }

    /** Handles `//`, `#`, and `--` single-line comments when enabled for the current language. */
    private fun tryLineComment(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int? {
        val markerLen =
            when {
                allowSlashLine && CodeSyntaxRules.isSlashCommentStart(line, index) ->
                    if (line.startsWith("///", index) || line.startsWith("//!", index)) DOC_MARKER_LEN else 2
                CodeSyntaxRules.isHashCommentStart(line, index, allowHash, isPython) -> 1
                CodeSyntaxRules.isDashCommentStart(line, index, allowDash) -> 2
                else -> null
            } ?: return null
        if (codeStart < index) segments += CodeSegment(CodeSegmentKind.Code, codeStart, index)
        segments += CodeSegment(CodeSegmentKind.CommentMarker, index, index + markerLen, label = "comment")
        if (index + markerLen < line.length) {
            segments += CodeSegment(CodeSegmentKind.CommentBody, index + markerLen, line.length)
        }
        return line.length
    }

    /** Handles quoted string literals, Rust char literals, and backtick template literals. */
    private fun tryQuoteOrTemplate(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int? =
        when (line[index]) {
            '`' -> consumeBacktick(line, index, codeStart, segments)
            '"', '\'' -> consumeQuotedString(line, index, codeStart, segments)
            else -> null
        }

    /** Consumes a single-line or multi-line backtick template literal while shielding comment markers. */
    private fun consumeBacktick(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int {
        val close = CodeSyntaxRules.findClosingQuote(line, index, '`', rawBacktick)
        return if (close >= 0) {
            segments += CodeSegment(CodeSegmentKind.Code, codeStart, close + 1)
            close + 1
        } else {
            state = CodeLexerState.Template
            segments += CodeSegment(CodeSegmentKind.Code, codeStart, line.length)
            line.length
        }
    }

    /** Consumes a quoted string literal, classifying natural prose strings separately from symbolic code strings. */
    private fun consumeQuotedString(
        line: String,
        index: Int,
        codeStart: Int,
        segments: MutableList<CodeSegment>,
    ): Int? {
        val close = CodeSyntaxRules.closingQuoteFor(line, index, lang) ?: return null
        val inner = line.substring(index + 1, close)
        if (CodeBlockLexer.isNaturalProseLiteral(inner)) {
            if (codeStart < index) segments += CodeSegment(CodeSegmentKind.Code, codeStart, index)
            segments += CodeSegment(CodeSegmentKind.ProseString, index, close + 1)
        } else {
            segments += CodeSegment(CodeSegmentKind.Code, codeStart, close + 1)
        }
        return close + 1
    }

    /** Continues scanning a multi-line `/* ... */` block comment, stripping decorative leading `*`. */
    private fun scanBlockComment(
        line: String,
        startIndex: Int,
        segments: MutableList<CodeSegment>,
    ) {
        val close = line.indexOf("*/", startIndex)
        val contentEnd = if (close >= 0) close else line.length
        val bodyStart = stripBlockCommentMargin(line, startIndex, contentEnd)
        appendBlockCommentSegment(line, bodyStart, contentEnd, close, segments)
        if (close >= 0) {
            state = CodeLexerState.Normal
            val after = close + BLOCK_MARKER_LEN
            if (after < line.length && !line.substring(after).isBlank()) scanNormal(line, after, segments)
        }
    }

    /** Continues scanning a multi-line triple-quoted docstring until its closing delimiter. */
    private fun scanTripleQuote(
        line: String,
        startIndex: Int,
        delim: String,
        segments: MutableList<CodeSegment>,
    ) {
        val close = line.indexOf(delim, startIndex)
        val contentEnd = if (close >= 0) close else line.length
        if (startIndex < contentEnd && !line.substring(startIndex, contentEnd).isBlank()) {
            val closeStart = if (close >= 0) close else contentEnd
            val closeEnd = if (close >= 0) close + TRIPLE_QUOTE_LEN else contentEnd
            segments += CodeSegment(CodeSegmentKind.DocstringBody, startIndex, contentEnd, null, closeStart, closeEnd)
        } else if (close >= 0) {
            segments += CodeSegment(CodeSegmentKind.DocstringMarker, close, close + TRIPLE_QUOTE_LEN, "end docstring")
        }
        if (close >= 0) {
            state = CodeLexerState.Normal
            val after = close + TRIPLE_QUOTE_LEN
            if (after < line.length && !line.substring(after).isBlank()) scanNormal(line, after, segments)
        }
    }

    /** Continues scanning a multi-line backtick template or non-Python raw triple-quoted string. */
    private fun scanTemplate(
        line: String,
        startIndex: Int,
        segments: MutableList<CodeSegment>,
    ) {
        val closeEnd =
            if (state == CodeLexerState.RawTripleDouble) {
                val close = line.indexOf(TRIPLE_DOUBLE, startIndex)
                if (close >= 0) close + TRIPLE_QUOTE_LEN else -1
            } else {
                val close = CodeSyntaxRules.findClosingQuote(line, startIndex - 1, '`', rawBacktick)
                if (close >= 0) close + 1 else -1
            }
        if (closeEnd >= 0) {
            segments += CodeSegment(CodeSegmentKind.Code, startIndex, closeEnd)
            state = CodeLexerState.Normal
            if (closeEnd < line.length) scanNormal(line, closeEnd, segments)
        } else if (startIndex < line.length) {
            segments += CodeSegment(CodeSegmentKind.Code, startIndex, line.length)
        }
    }

    private companion object {
        const val SHEBANG_LENGTH = 2
        const val BLOCK_MARKER_LEN = 2
        const val DOC_MARKER_LEN = 3
        const val TRIPLE_QUOTE_LEN = 3
        const val TRIPLE_DOUBLE = "\"\"\""
        const val TRIPLE_SINGLE = "'''"
    }
}

private const val BLOCK_CLOSE_LEN = 2
private const val BLOCK_DOC_OPEN_LEN = 3

/** Appends comment marker and optional body for a block-comment opening at [index] and returns the next offset. */
private fun appendOpenedBlockComment(
    line: String,
    index: Int,
    close: Int,
    segments: MutableList<CodeSegment>,
): Int {
    val isDocOpen = line.startsWith("/**", index) && (close < 0 || close >= index + BLOCK_DOC_OPEN_LEN)
    val markerLen = if (isDocOpen) BLOCK_DOC_OPEN_LEN else BLOCK_CLOSE_LEN
    val bodyStart = index + markerLen
    return if (close >= 0) {
        segments +=
            CodeSegment(
                CodeSegmentKind.CommentMarker,
                index,
                bodyStart,
                label = "comment",
                closeStart = close,
                closeEnd = close + BLOCK_CLOSE_LEN,
            )
        if (bodyStart < close) segments += CodeSegment(CodeSegmentKind.CommentBody, bodyStart, close)
        close + BLOCK_CLOSE_LEN
    } else {
        segments += CodeSegment(CodeSegmentKind.CommentMarker, index, bodyStart, label = "comment")
        if (bodyStart < line.length) segments += CodeSegment(CodeSegmentKind.CommentBody, bodyStart, line.length)
        line.length
    }
}

/** Skips leading whitespace and one optional decorative `*` margin inside a block comment line. */
private fun stripBlockCommentMargin(
    line: String,
    startIndex: Int,
    contentEnd: Int,
): Int {
    var bodyStart = startIndex
    while (bodyStart < contentEnd && line[bodyStart].isWhitespace()) bodyStart++
    if (bodyStart < contentEnd && line[bodyStart] == '*') {
        bodyStart++
        if (bodyStart < contentEnd && line[bodyStart] == ' ') bodyStart++
    }
    return bodyStart
}

/** Appends either the comment body or a standalone closing `end comment` marker for one block-comment line. */
private fun appendBlockCommentSegment(
    line: String,
    bodyStart: Int,
    contentEnd: Int,
    close: Int,
    segments: MutableList<CodeSegment>,
) {
    val hasBody = bodyStart < contentEnd && !line.substring(bodyStart, contentEnd).isBlank()
    if (hasBody) {
        val closeStart = if (close >= 0) close else contentEnd
        val closeEnd = if (close >= 0) close + BLOCK_CLOSE_LEN else contentEnd
        segments += CodeSegment(CodeSegmentKind.CommentBody, bodyStart, contentEnd, null, closeStart, closeEnd)
    } else if (close >= 0) {
        segments += CodeSegment(CodeSegmentKind.CommentMarker, close, close + BLOCK_CLOSE_LEN, "end comment")
    }
}

private const val DOCSTRING_QUOTE_LEN = 3

/** Appends Python docstring opening segments and returns the same-line closing offset, or `-1` if multi-line. */
private fun appendOpenedDocstring(
    line: String,
    index: Int,
    codeStart: Int,
    delim: String,
    segments: MutableList<CodeSegment>,
): Int {
    if (codeStart < index) segments += CodeSegment(CodeSegmentKind.Code, codeStart, index)
    val bodyStart = index + DOCSTRING_QUOTE_LEN
    val close = line.indexOf(delim, bodyStart)
    if (close >= 0) {
        segments +=
            CodeSegment(
                CodeSegmentKind.DocstringMarker,
                index,
                bodyStart,
                label = "docstring",
                closeStart = close,
                closeEnd = close + DOCSTRING_QUOTE_LEN,
            )
        if (bodyStart < close) segments += CodeSegment(CodeSegmentKind.DocstringBody, bodyStart, close)
    } else {
        segments += CodeSegment(CodeSegmentKind.DocstringMarker, index, bodyStart, label = "docstring")
        if (bodyStart < line.length) segments += CodeSegment(CodeSegmentKind.DocstringBody, bodyStart, line.length)
    }
    return close
}
