package dev.ipf.whitenoise.android.audio.tts.speech

/** Language-specific comment, quote, shebang, and unified-diff recognition helpers for [CodeBlockLexer]. */
internal object CodeSyntaxRules {
    private const val DIFF_FILE_MARKER_LEN = 3
    private const val HUNK_MARKER_LEN = 2

    val noSlashLineCommentLanguages =
        setOf(
            "py",
            "python",
            "python3",
            "sh",
            "bash",
            "zsh",
            "fish",
            "shell",
            "rb",
            "ruby",
            "yaml",
            "yml",
            "toml",
            "make",
            "makefile",
            "pl",
            "perl",
            "r",
            "dockerfile",
            "nix",
            "ps1",
            "powershell",
        )
    val noBlockCommentLanguages = noSlashLineCommentLanguages - "nix"
    val hashCommentLanguages =
        setOf(
            "py",
            "python",
            "python3",
            "sh",
            "bash",
            "zsh",
            "fish",
            "shell",
            "rb",
            "ruby",
            "yaml",
            "yml",
            "toml",
            "make",
            "makefile",
            "pl",
            "perl",
            "r",
            "dockerfile",
            "nix",
            "ps1",
            "powershell",
        )
    val dashCommentLanguages =
        setOf("sql", "postgres", "postgresql", "sqlite", "mysql", "lua", "hs", "haskell", "elm", "ada", "vhdl")
    val rawBacktickLanguages = setOf("go", "golang", "sql")
    val rustLanguages = setOf("rs", "rust")
    val diffLanguages = setOf("diff", "patch")
    val pythonLanguages = setOf("py", "python", "python3")

    private val shebangPattern = Regex("^#!\\s*/")
    private val preprocessorDirectives =
        Regex(
            "^#(?:include|define|ifdef|ifndef|endif|else|elif|if|undef|pragma|error|warning|line|region|endregion)\\b",
        )
    private val hexColorPattern = Regex("^#[0-9a-fA-F]{3,8}\\b")
    private val rustCharLiteral = Regex("^'(?:[^'\\\\]|\\\\(?:[nrt0'\"\\\\]|x[0-9a-fA-F]{2}|u\\{[0-9a-fA-F]+\\}))'")

    /** Returns true for a POSIX shebang (`#!/...`) on line 0, excluding Rust inner attributes (`#![...]`). */
    fun isShebangLine(
        line: String,
        lineIndex: Int,
    ): Boolean = lineIndex == 0 && shebangPattern.containsMatchIn(line)

    /** Classifies unified diff header, hunk, added, and removed lines into structured segments. */
    fun tryDiffLine(
        line: String,
        segments: MutableList<CodeSegment>,
    ): Boolean =
        when {
            line.startsWith("--- ") -> addDiffPrefix(line, DIFF_FILE_MARKER_LEN, "old file", segments)
            line.startsWith("+++ ") -> addDiffPrefix(line, DIFF_FILE_MARKER_LEN, "new file", segments)
            line.startsWith("@@ ") -> addDiffHunk(line, segments)
            line.startsWith("+") && !line.startsWith("+++") -> addDiffPrefix(line, 1, "added", segments)
            line.startsWith("-") && !line.startsWith("---") -> addDiffPrefix(line, 1, "removed", segments)
            else -> false
        }

    /** Appends a diff prefix segment and the remaining line body as code. */
    private fun addDiffPrefix(
        line: String,
        markerLen: Int,
        label: String,
        segments: MutableList<CodeSegment>,
    ): Boolean {
        segments += CodeSegment(CodeSegmentKind.DiffPrefix, 0, markerLen, label = label)
        val bodyStart = if (markerLen > 1 && line.getOrNull(markerLen) == ' ') markerLen + 1 else markerLen
        if (bodyStart < line.length) segments += CodeSegment(CodeSegmentKind.Code, bodyStart, line.length)
        return true
    }

    /** Appends a diff hunk header segment (`@@ ... @@`) and any trailing context signature. */
    private fun addDiffHunk(
        line: String,
        segments: MutableList<CodeSegment>,
    ): Boolean {
        val close = line.indexOf("@@", HUNK_MARKER_LEN)
        val hunkEnd = if (close >= 0) close + HUNK_MARKER_LEN else line.length
        segments += CodeSegment(CodeSegmentKind.DiffHunk, 0, hunkEnd)
        if (hunkEnd < line.length) segments += CodeSegment(CodeSegmentKind.Code, hunkEnd, line.length)
        return true
    }

    /** Returns true when `//` at [index] starts a line comment rather than a URL scheme like `https://`. */
    fun isSlashCommentStart(
        line: String,
        index: Int,
    ): Boolean {
        if (!line.startsWith("//", index)) return false
        return index == 0 || line[index - 1].isWhitespace() || line[index - 1] in ";,)}]"
    }

    /** Returns true when `#` at [index] starts a hash comment, keeping tagged Python comments unfiltered. */
    fun isHashCommentStart(
        line: String,
        index: Int,
        allowHash: Boolean,
        isPython: Boolean = false,
    ): Boolean {
        val precededOk = isPython || index == 0 || line[index - 1].isWhitespace()
        if (!allowHash || line[index] != '#' || !precededOk) return false
        val rest = line.substring(index)
        val isRustAttr = rest.startsWith("#[") || rest.startsWith("#![")
        val isDirectiveOrColor = preprocessorDirectives.containsMatchIn(rest) || hexColorPattern.containsMatchIn(rest)
        return isPython || (!isRustAttr && !isDirectiveOrColor)
    }

    /** Returns true when `--` at [index] starts a SQL/Lua/Haskell line comment. */
    fun isDashCommentStart(
        line: String,
        index: Int,
        allowDash: Boolean,
    ): Boolean {
        if (!allowDash || !line.startsWith("--", index)) return false
        return index == 0 || line[index - 1].isWhitespace() || line[index - 1] in ";,)]"
    }

    /** Returns the closing quote index for a string or char literal at [start], respecting Rust lifetimes. */
    fun closingQuoteFor(
        line: String,
        start: Int,
        lang: String?,
    ): Int? {
        if (line[start] == '"') {
            return findClosingQuote(line, start, '"', rawEscape = false).takeIf { it >= 0 }
        }
        return when {
            lang in rustLanguages -> rustCharLiteral.find(line.substring(start))?.let { start + it.range.last }
            lang == null && isLikelyLifetime(line, start) -> null
            else -> findClosingQuote(line, start, '\'', rawEscape = false).takeIf { it >= 0 }
        }
    }

    /** Finds the matching closing [quote] after [start] on [line], or -1 if unclosed on this line. */
    fun findClosingQuote(
        line: String,
        start: Int,
        quote: Char,
        rawEscape: Boolean,
    ): Int {
        var i = start + 1
        var close = -1
        while (i < line.length && close < 0) {
            if (!rawEscape && line[i] == '\\' && i + 1 < line.length) {
                i += 2
            } else if (line[i] == quote) {
                close = i
            } else {
                i++
            }
        }
        return close
    }

    /** Heuristic for untagged code to avoid mistaking `&'a` or `<'a` Rust lifetimes for quoted strings. */
    private fun isLikelyLifetime(
        line: String,
        start: Int,
    ): Boolean {
        val prev = line.getOrNull(start - 1) ?: return false
        val next = line.getOrNull(start + 1)
        return prev in "<&" && (next?.isLetter() == true || next == '_')
    }
}
