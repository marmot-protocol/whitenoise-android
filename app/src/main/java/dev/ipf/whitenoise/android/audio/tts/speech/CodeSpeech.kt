package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange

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
                "|0[xX][0-9A-Fa-f](?:_?[0-9A-Fa-f])*+" +
                "|0[bB][01](?:_?[01])*+" +
                "|(?<=^|\\s)--[\\p{L}][\\p{L}\\p{N}_-]*" +
                "|[0-9]+(?:_[0-9]+)*+(?:\\.[0-9]+(?:_[0-9]+)*+)?" +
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
