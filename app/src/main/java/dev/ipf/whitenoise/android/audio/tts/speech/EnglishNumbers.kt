package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange

internal object EnglishNumbers {
    private val small =
        listOf(
            "zero",
            "one",
            "two",
            "three",
            "four",
            "five",
            "six",
            "seven",
            "eight",
            "nine",
            "ten",
            "eleven",
            "twelve",
            "thirteen",
            "fourteen",
            "fifteen",
            "sixteen",
            "seventeen",
            "eighteen",
            "nineteen",
        )
    private val tens = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

    // Decimal place values are the grammar of English cardinal numbers.
    @Suppress("MagicNumber")
    fun cardinal(n: Long): String =
        when {
            n < 0 -> "negative ${cardinal(-n)}"
            n < 20 -> small[n.toInt()]
            n < 100 -> tens[(n / 10).toInt()] + if (n % 10 == 0L) "" else "-${cardinal(n % 10)}"
            n < 1000 -> "${cardinal(n / 100)} hundred" + if (n % 100 == 0L) "" else " ${cardinal(n % 100)}"
            else -> {
                val (scale, name) =
                    listOf(
                        1_000_000_000_000L to "trillion",
                        1_000_000_000L to "billion",
                        1_000_000L to "million",
                        1000L to "thousand",
                    ).first {
                        n >=
                            it.first
                    }
                "${cardinal(n / scale)} $name" + if (n % scale == 0L) "" else " ${cardinal(n % scale)}"
            }
        }

    fun digits(value: String): String =
        value
            .map {
                if (it.isDigit()) {
                    small[it.digitToInt()]
                } else {
                    when (it) {
                        '.' -> "point"
                        ',' -> "comma"
                        '/' -> "slash"
                        '-' -> "dash"
                        else -> it.toString()
                    }
                }
            }.joinToString(" ")

    fun ordinal(n: Int): String {
        val word = cardinal(n.toLong())
        val suffix =
            mapOf(
                "one" to "first",
                "two" to "second",
                "three" to "third",
                "five" to "fifth",
                "eight" to "eighth",
                "nine" to "ninth",
                "twelve" to "twelfth",
            )
        val last = word.substringAfterLast(' ').substringAfterLast('-')
        return word.dropLast(last.length) +
            (suffix[last] ?: if (last.endsWith("y")) last.dropLast(1) + "ieth" else last + "th")
    }

    // These historical year ranges and century divisions define the reading convention.
    @Suppress("MagicNumber")
    fun year(n: Int): String =
        if (n in 2010..2099 ||
            n in 1100..1999 &&
            n % 100 != 0
        ) {
            val remainder = n % 100
            "${cardinal((n / 100).toLong())} " +
                if (remainder in 1..9) "oh ${cardinal(remainder.toLong())}" else cardinal(remainder.toLong())
        } else {
            cardinal(n.toLong())
        }

    private val numericPattern = Regex("[0-9]+(?:[.,][0-9]+)*")
    private val groupedCommaPattern = Regex("[1-9][0-9]{0,2}(?:,[0-9]{3})+")
    private val groupedDotPattern = Regex("[1-9][0-9]{0,2}(?:\\.[0-9]{3})+")
    private val commaDecimalLanguages = setOf("de", "fr")

    /** Canonical separators, without deriving source format from the voice. */
    fun canonical(
        raw: String,
        context: SpeechContext,
    ): String? {
        if (raw.count(Char::isDigit) > MAX_CANONICAL_DIGITS) return null
        val token = raw.removePrefix("+").removePrefix("-").removePrefix("−")
        val normalized =
            when {
                !numericPattern.matches(token) -> null
                context.sourceFormatLocale != null ->
                    canonicalWithLocale(token, context.sourceFormatLocale.language)
                '.' in token && ',' in token -> canonicalMixedSeparators(token)
                else -> canonicalSingleSeparator(token)
            }
        return normalized?.let { (if (raw.startsWith('-') || raw.startsWith('−')) "-" else "") + it }
    }

    private fun groupedInteger(
        token: String,
        separator: Char,
    ): Boolean =
        when (separator) {
            ',' -> groupedCommaPattern.matches(token)
            '.' -> groupedDotPattern.matches(token)
            else -> Regex("[1-9][0-9]{0,2}(?:${Regex.escape(separator.toString())}[0-9]{3})+").matches(token)
        }

    private fun canonicalWithLocale(
        token: String,
        language: String,
    ): String? {
        val decimal = if (language in commaDecimalLanguages) ',' else '.'
        val group = if (decimal == '.') ',' else '.'
        val parts = token.split(decimal)
        val invalidInteger = group in parts[0] && !groupedInteger(parts[0], group)
        val invalidFraction = parts.size == 2 && group in parts[1]
        return if (parts.size > 2 || invalidInteger || invalidFraction) {
            null
        } else {
            parts[0].replace(group.toString(), "") + if (parts.size == 2) ".${parts[1]}" else ""
        }
    }

    private fun canonicalMixedSeparators(token: String): String? {
        val decimal = if (token.lastIndexOf('.') > token.lastIndexOf(',')) '.' else ','
        val group = if (decimal == '.') ',' else '.'
        val parts = token.split(decimal)
        return if (parts.size != 2 || !groupedInteger(parts[0], group)) {
            null
        } else {
            parts[0].replace(group.toString(), "") + "." + parts[1]
        }
    }

    private fun canonicalSingleSeparator(token: String): String? {
        val separator = if (',' in token) ',' else '.'
        val parts = token.split(separator)
        return when {
            parts.size > 2 -> token.takeIf { groupedInteger(it, separator) }?.replace(separator.toString(), "")
            parts.size == 2 ->
                token.takeUnless {
                    separator == ',' || parts[1].length == GROUP_DIGITS && parts[0].toLongOrNull() != 0L
                }
            else -> token
        }
    }

    private const val MAX_CANONICAL_DIGITS = 15
    private const val GROUP_DIGITS = 3

    fun number(
        raw: String,
        context: SpeechContext,
        allowAmbiguous: Boolean = false,
    ): String? {
        val canonical =
            canonical(raw, context)
                ?: return if (allowAmbiguous && raw.length <= 24) digits(raw).replace("point", "dot") else null
        val negative = canonical.startsWith('-')
        val value = canonical.removePrefix("-")
        val parts = value.split('.')
        val integer = parts[0]
        val spoken = if (integer.length > 1 && integer.startsWith('0')) digits(integer) else cardinal(integer.toLong())
        return (if (negative) "negative " else "") + spoken + if (parts.size == 2) " point ${digits(parts[1])}" else ""
    }
}

data class DiagramRelation(
    val spoken: TtsTextRange,
    val sources: List<SpeechSourceSpan>,
)

data class DiagramNarration(
    val recognized: Boolean,
    val verbalized: VerbalizedText,
    val relations: List<DiagramRelation>,
)

object DiagramSpeech {
    private const val MIN_BOX_LINE_COUNT = 3
    private const val LABEL = "[\\p{L}\\p{N}_]+(?: +[\\p{L}\\p{N}_]+)*"
    private val arrowGrammar = Regex(" *$LABEL(?: *(?:->|→) *$LABEL)+ *")
    private val treeRootGrammar = Regex(" *$LABEL *")
    private val treeBranchGrammar = Regex("[ │]*(?:├──|└──) $LABEL *")
    private val boxBorderGrammar = Regex("\\+[-─]{3,}\\+")
    private val boxBodyGrammar = Regex("[|│].*[|│]")
    private val arrowLabelPattern = Regex("[^>→-]+")
    private val dashRunPattern = Regex("[-─]{3,}")

    fun recognizes(source: String): Boolean {
        val lines = source.lines()
        return arrowGrammar.matches(source) || isTree(lines) || isBox(lines)
    }

    fun narrate(
        source: String,
        leafId: String,
        languageTag: String?,
        context: SpeechContext,
    ): DiagramNarration =
        when {
            context.voiceLocale.language != "en" ->
                DiagramNarration(false, literalText(source, leafId, SpeechLocaleSupport.Literal), emptyList())
            context.mode == SpeechMode.LiteralCode ->
                DiagramNarration(
                    false,
                    CodeSpeech.narrate(source, leafId, languageTag, SpeechRole.CodeBlock, context),
                    emptyList(),
                )
            languageTag.isNullOrBlank() &&
                arrowGrammar.matches(source) ->
                arrows(source, leafId)
            languageTag.isNullOrBlank() && isTree(source.lines()) -> tree(source.lines(), leafId)
            else -> fallback(source, leafId, languageTag, context)
        }

    private fun arrows(
        source: String,
        leafId: String,
    ): DiagramNarration {
        val builder = NarrationBuilder()
        val relations = mutableListOf<DiagramRelation>()
        val labels =
            arrowLabelPattern
                .findAll(source)
                .mapNotNull { match ->
                    val leading = match.value.length - match.value.trimStart().length
                    val label = match.value.trim()
                    label.takeIf(String::isNotEmpty)?.let {
                        label to
                            SpeechSourceSpan(
                                leafId,
                                match.range.first + leading,
                                match.range.first + leading + label.length,
                            )
                    }
                }.toList()
        for (index in 0 until labels.lastIndex) {
            if (index > 0) builder.add(" ")
            val start = builder.length
            val (from, fromSpan) = labels[index]
            val (to, toSpan) = labels[index + 1]
            builder.add(from, listOf(fromSpan), SpeechMappingKind.Replacement)
            builder.add(" points to ")
            builder.add(to, listOf(toSpan), SpeechMappingKind.Replacement)
            builder.add(".")
            relations += DiagramRelation(TtsTextRange(start, builder.length), listOf(fromSpan, toSpan))
        }
        return DiagramNarration(true, builder.build(), relations)
    }

    private fun isTree(lines: List<String>): Boolean =
        lines.size > 1 &&
            treeRootGrammar.matches(lines[0]) &&
            lines.drop(1).all(treeBranchGrammar::matches)

    private fun isBox(lines: List<String>): Boolean =
        lines.size >= MIN_BOX_LINE_COUNT &&
            boxBorderGrammar.matches(lines.first()) &&
            boxBorderGrammar.matches(lines.last()) &&
            lines.subList(1, lines.lastIndex).all(boxBodyGrammar::matches)

    private fun tree(
        lines: List<String>,
        leafId: String,
    ): DiagramNarration {
        val builder = NarrationBuilder()
        var offset = 0
        lines.forEachIndexed { index, line ->
            val label = if (index == 0) line.trim() else line.substringAfter("──").trim()
            val local = line.indexOf(label)
            if (index > 0) builder.add(" Child: ")
            builder.add(
                label,
                listOf(SpeechSourceSpan(leafId, offset + local, offset + local + label.length)),
                SpeechMappingKind.Replacement,
            )
            builder.add(".")
            offset += line.length + 1
        }
        return DiagramNarration(true, builder.build(), emptyList())
    }

    private fun fallback(
        source: String,
        leafId: String,
        languageTag: String?,
        context: SpeechContext,
    ): DiagramNarration {
        val builder = NarrationBuilder()
        builder.add("Diagram, reading line by line. ")
        var cursor = 0
        for (match in dashRunPattern.findAll(source)) {
            if (cursor <
                match.range.first
            ) {
                builder.append(
                    CodeSpeech
                        .narrate(
                            source.substring(cursor, match.range.first),
                            leafId,
                            languageTag,
                            SpeechRole.CodeBlock,
                            context,
                        ).shiftSources(cursor),
                )
            }
            builder.add(
                "${EnglishNumbers.cardinal(match.value.length.toLong())} dashes ",
                listOf(
                    SpeechSourceSpan(
                        leafId,
                        match.range.first,
                        match.range.last + 1,
                    ),
                ),
                SpeechMappingKind.Replacement,
            )
            cursor = match.range.last + 1
        }
        if (cursor <
            source.length
        ) {
            builder.append(
                CodeSpeech
                    .narrate(
                        source.substring(cursor),
                        leafId,
                        languageTag,
                        SpeechRole.CodeBlock,
                        context,
                    ).shiftSources(cursor),
            )
        }
        return DiagramNarration(false, builder.build(), emptyList())
    }
}

internal fun VerbalizedText.shiftSources(offset: Int): VerbalizedText =
    copy(
        runs =
            runs.map { run ->
                run.copy(
                    sources =
                        run.sources.map {
                            it.copy(
                                start =
                                    it.start + offset,
                                end = it.end + offset,
                            )
                        },
                )
            },
    )
