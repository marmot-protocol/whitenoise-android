package dev.ipf.whitenoise.android.audio.tts.speech

import java.util.Locale

/** Ordered whole-token recognition. Rejected structures never enter a later rule. */
object SpokenForms {
    // Repeated groups in speech patterns are possessive (`*+`, `++`). The JVM's regex engine recurses once per
    // repetition of a group it may backtrack into, so a long run of separated numbers overflowed the stack there, and
    // Android's engine reads such runs faster without the saved backtracking. Nothing that follows a number starts
    // with a digit or a separator, so giving no repetition back finds the same tokens.
    private const val NUM = "[+−-]?[0-9]+(?:[.,][0-9]+)*+"
    private const val MONTHS =
        "January|February|March|April|May|June|July|August|September|October|November|December|" +
            "Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec"
    private val units =
        linkedMapOf(
            "m/s²" to ("meter per second squared" to "meters per second squared"),
            "km/h" to ("kilometer per hour" to "kilometers per hour"),
            "MB/s" to ("megabyte per second" to "megabytes per second"),
            "Mb/s" to ("megabit per second" to "megabits per second"),
            "kbps" to ("kilobit per second" to "kilobits per second"),
            "Mbps" to ("megabit per second" to "megabits per second"),
            "Gbps" to ("gigabit per second" to "gigabits per second"),
            "KiB" to ("kibibyte" to "kibibytes"),
            "MiB" to ("mebibyte" to "mebibytes"),
            "GiB" to ("gibibyte" to "gibibytes"),
            "TiB" to ("tebibyte" to "tebibytes"),
            "KB" to ("kilobyte" to "kilobytes"),
            "kB" to ("kilobyte" to "kilobytes"),
            "MB" to ("megabyte" to "megabytes"),
            "GB" to ("gigabyte" to "gigabytes"),
            "TB" to ("terabyte" to "terabytes"),
            "kHz" to ("kilohertz" to "kilohertz"),
            "MHz" to ("megahertz" to "megahertz"),
            "GHz" to ("gigahertz" to "gigahertz"),
            "ms" to ("millisecond" to "milliseconds"),
            "us" to ("microsecond" to "microseconds"),
            "µs" to ("microsecond" to "microseconds"),
            "μs" to ("microsecond" to "microseconds"),
            "ns" to ("nanosecond" to "nanoseconds"),
            "px" to ("pixel" to "pixels"),
            "dp" to ("d p" to "d p"),
            "sp" to ("s p" to "s p"),
            "fps" to ("frame per second" to "frames per second"),
            "rpm" to ("r p m" to "r p m"),
            "kg" to ("kilogram" to "kilograms"),
            "Mg" to ("megagram" to "megagrams"),
            "mg" to ("milligram" to "milligrams"),
            "µg" to ("microgram" to "micrograms"),
            "μg" to ("microgram" to "micrograms"),
            "mcg" to ("microgram" to "micrograms"),
            "g" to ("gram" to "grams"),
            "t" to ("tonne" to "tonnes"),
            "lbs" to ("pound" to "pounds"),
            "lb" to ("pound" to "pounds"),
            "oz" to ("ounce" to "ounces"),
            "st" to ("stone" to "stone"),
            "m²" to ("square meter" to "square meters"),
            "m³" to ("cubic meter" to "cubic meters"),
            "mL" to ("milliliter" to "milliliters"),
            "L" to ("liter" to "liters"),
            "km" to ("kilometer" to "kilometers"),
            "cm" to ("centimeter" to "centimeters"),
            "mm" to ("millimeter" to "millimeters"),
            "°C" to ("degree Celsius" to "degrees Celsius"),
            "°F" to ("degree Fahrenheit" to "degrees Fahrenheit"),
            "Hz" to ("hertz" to "hertz"),
            "kW" to ("kilowatt" to "kilowatts"),
            "W" to ("watt" to "watts"),
            "V" to ("volt" to "volts"),
            "mA" to ("milliampere" to "milliamperes"),
            "A" to ("ampere" to "amperes"),
            "kWh" to ("kilowatt hour" to "kilowatt hours"),
            "J" to ("joule" to "joules"),
            "h" to ("hour" to "hours"),
            "min" to ("minute" to "minutes"),
            "s" to ("second" to "seconds"),
            "sats" to ("satoshi" to "satoshis"),
            "sat" to ("satoshi" to "satoshis"),
            "BTC" to ("bitcoin" to "bitcoin"),
            "tons" to ("ton" to "tons"),
            "m" to ("meter" to "meters"),
            "in" to ("inch" to "inches"),
        )
    private val attachedOnlyUnits = setOf("us")
    private val spacedUnitPattern =
        units.keys
            .filterNot { it in attachedOnlyUnits }
            .sortedByDescending(String::length)
            .joinToString("|", transform = Regex::escape)
    private val attachedUnitPattern =
        attachedOnlyUnits.sortedByDescending(String::length).joinToString("|", transform = Regex::escape)
    private val candidates =
        Regex(
            listOf(
                "https?://[^\\s]+",
                TokenSpeechSummarizer.candidatePattern,
                "0[xX][0-9A-Fa-f]+(?![\\p{L}\\p{N}])",
                "[0-9]+(?:st|nd|rd|th)(?![\\p{L}])",
                "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+(?:Z|[+-][0-9:]+)?",
                "(?:$MONTHS) [0-9]{1,2}(?:st|nd|rd|th)?(?:[–-][0-9]{1,2})?,? [0-9]{4}",
                "[0-9]{1,2} (?:$MONTHS) [0-9]{4}",
                "[0-9]{4}-W[0-9]+-[0-9]+",
                "[0-9]{4}-[0-9]{2}-[0-9]{2}",
                "[0-9]+[/.][0-9]+[/.][0-9]+(?!\\.?[0-9])",
                "[0-9]{4}-[0-9]{2,3}",
                "[0-9]{1,2}:[0-9]{1,2}(?::[0-9]{1,2}(?:\\.[0-9]+)?)?(?: ?[ap]\\.m\\.| ?[AP]M)?",
                "PT(?:[0-9]+H)?(?:[0-9]+M)?(?:[0-9]+S)?",
                // Each component checks its own end, so the repetition stops where backtracking used to settle:
                // before a component that runs into a letter.
                "v[0-9]+(?:\\.[0-9]+(?![\\p{L}\\p{N}]))++",
                "[0-9]+(?:\\.[0-9]+(?![\\p{L}\\p{N}])){2,}+",
                "[0-9]+(?:\\.[0-9]+)?e[+-]?[0-9]+",
                "[0-9]+ [0-9]+/[0-9]+",
                "[0-9]+/[0-9]+",
                "\\(?-?(?:[$£€¥]|[A-Z]{3} )(?>$NUM)(?:[kKmMbBtT])?(?:/mo)?\\)?(?![\\p{L}])",
                "$NUM (?:[A-Z]{3})(?![\\p{L}])",
                "(?:$NUM(?:[–-]$NUM)?½?)(?: ?(?:$spacedUnitPattern)|(?:$attachedUnitPattern))(?![\\p{L}\\p{N}])",
                "(?>$NUM)(?:st|nd|rd|th|%)?(?![\\p{L}])",
                "[0-9]+[\\p{L}][\\p{L}\\p{N}]*",
                "[\\p{L}_][\\p{L}\\p{N}_]*(?:['’][\\p{L}]+)*+",
            ).joinToString("|"),
        )

    /** Verbalizes supported English prose forms, quantities, and opaque tokens with exact provenance. */
    fun verbalize(
        source: String,
        leafId: String,
        context: SpeechContext,
    ): VerbalizedText {
        if (context.voiceLocale.language != "en") return literalText(source, leafId, SpeechLocaleSupport.Literal)
        val builder = NarrationBuilder()
        var cursor = 0
        for (match in candidates.scanAll(source)) {
            if (match.range.first > cursor) {
                val gap = source.substring(cursor, match.range.first)
                if (gap.isBlank()) {
                    builder.add(gap)
                } else {
                    builder.add(
                        gap,
                        listOf(SpeechSourceSpan(leafId, cursor, match.range.first)),
                        SpeechMappingKind.Identity,
                    )
                }
            }
            val token = match.value
            val preceding = source.substring(maxOf(0, match.range.first - CONTEXT_LOOKBEHIND), match.range.first)
            val replacement =
                TokenSpeechSummarizer.summarize(token, context)
                    ?: if (token.count(Char::isDigit) > MAX_TOKEN_DIGITS) null else recognize(token, context, preceding)
            builder.add(
                replacement ?: token,
                listOf(SpeechSourceSpan(leafId, match.range.first, match.range.last + 1)),
                if (replacement == null) SpeechMappingKind.Identity else SpeechMappingKind.Replacement,
            )
            cursor = match.range.last + 1
        }
        if (cursor < source.length) {
            builder.add(
                source.substring(cursor),
                listOf(SpeechSourceSpan(leafId, cursor, source.length)),
                SpeechMappingKind.Identity,
            )
        }
        return builder.build()
    }

    private val versionPattern = Regex("v[0-9]+(?:\\.[0-9]+)++|[0-9]+(?:\\.[0-9]+){2,}+")
    private val hexLiteralPattern = Regex("0[xX][0-9A-Fa-f]+")
    private val calendarRejectPattern =
        Regex(
            "[0-9]{4}-.*|[0-9]+[/.][0-9]+[/.][0-9]+|(?:$MONTHS) .*|" +
                "[0-9]+ (?:$MONTHS) .*|.*T[0-9].*",
        )
    private val scientificPattern = Regex("[0-9.]+e[+-]?[0-9]+")
    private val durationPrecedingPattern = Regex("(?i)duration: *$")
    private val ratioPrecedingPattern = Regex("(?i)ratio:? *$")
    private val ordinalPattern = Regex("([0-9]+)(st|nd|rd|th)")
    private val measurePattern =
        Regex("($NUM(?:[–-]$NUM)?½?)( ?(?:$spacedUnitPattern)|(?:$attachedUnitPattern))")
    private val currencyCodePattern = Regex("[A-Z]{3} .*|.* [A-Z]{3}")
    private val lengthPrecedingPattern = Regex("(?i)length: *$")
    private val lengthOnlyUnits = setOf("m", "in")

    /** Fast check avoiding numeric regex evaluation for plain-word tokens without ASCII digits. */
    private fun hasAsciiDigit(token: String): Boolean {
        for (i in 0 until token.length) {
            if (token[i] in '0'..'9') return true
        }
        return false
    }

    /** Dispatches a candidate prose token to the most specific recognizer, keeping protected forms literal. */
    private fun recognize(
        token: String,
        context: SpeechContext,
        preceding: String,
    ): String? =
        when {
            !hasAsciiDigit(token) -> null
            token.startsWith("http") || hexLiteralPattern.matches(token) -> null
            token.startsWith("PT") -> ClockSpeech.duration(token)
            versionPattern.matches(token) -> version(token)
            else -> recognizeCalendarOrNumber(token, context, preceding)
        }

    /** Verbalizes dotted version or IP-shaped tokens digit by digit (`v2.0` -> `v two point zero`). */
    private fun version(token: String): String =
        (if (token.startsWith('v')) "v " else "") +
            token.removePrefix("v").split('.').joinToString(" point ") { EnglishNumbers.digits(it) }

    /** Recognizes dates, clocks, ratios, scientific notation, and quantities in specificity order. */
    private fun recognizeCalendarOrNumber(
        token: String,
        context: SpeechContext,
        preceding: String,
    ): String? {
        val calendar = CalendarSpeech.recognize(token, context)
        return when {
            calendar != null -> calendar
            calendarRejectPattern.matches(token) -> null
            ':' in token -> clockOrRatio(token, context, preceding)
            scientificPattern.matches(token) -> scientific(token, context)
            else -> recognizeQuantity(token, context, preceding)
        }
    }

    /** Recognizes colon-separated clocks, durations, and explicitly prefaced ratios. */
    private fun clockOrRatio(
        token: String,
        context: SpeechContext,
        preceding: String,
    ): String? {
        val duration =
            context.semanticHint == SpeechSemanticHint.Duration ||
                durationPrecedingPattern.containsMatchIn(preceding)
        val parts = token.split(':')
        val values = parts.map(String::toLongOrNull)
        val ratio =
            if (
                ratioPrecedingPattern.containsMatchIn(preceding) &&
                parts.size == 2 &&
                values.all { it != null }
            ) {
                values.filterNotNull().joinToString(" to ") { EnglishNumbers.cardinal(it) }
            } else {
                null
            }
        return ClockSpeech.clock(token, duration) ?: ratio
    }

    /** Verbalizes bounded scientific notation when explicitly hinted as numeric. */
    private fun scientific(
        token: String,
        context: SpeechContext,
    ): String? {
        val parts = token.split('e')
        val exponent = parts[1].toIntOrNull() ?: return null
        return if (context.semanticHint == SpeechSemanticHint.Number && exponent in 0..MAX_EXPONENT) {
            "${EnglishNumbers.number(parts[0], context)} times ten to the ${EnglishNumbers.ordinal(exponent)}"
        } else {
            null
        }
    }

    /** Recognizes scaled/plain currency, ordinals, measurements, fractions, percentages, and plain numbers. */
    private fun recognizeQuantity(
        token: String,
        context: SpeechContext,
        preceding: String,
    ): String? {
        val money = ScaledCurrencySpeech.recognize(token, context) ?: MoneySpeech.recognize(token, context)
        val ordinal = ordinalPattern.matchEntire(token)
        val measure = measurePattern.matchEntire(token)
        return when {
            money != null -> money
            isCurrency(token) -> null
            ordinal != null ->
                ordinal.groupValues[1]
                    .toIntOrNull()
                    ?.takeIf { it in 1..MAX_ORDINAL }
                    ?.let(EnglishNumbers::ordinal)
            measure != null -> measure(measure, context, preceding)
            '/' in token -> FractionSpeech.recognize(token, context)
            token.endsWith('%') -> EnglishNumbers.number(token.dropLast(1), context)?.let { "$it percent" }
            else -> EnglishNumbers.number(token, context)
        }
    }

    /** Returns true for currency-shaped tokens that must not fall back to bare number rules if rejected. */
    private fun isCurrency(token: String): Boolean =
        token.any { it in "$£€¥" } ||
            currencyCodePattern.matches(token) &&
            !token.endsWith(" BTC")

    /** Formats a matched quantity and unit with singular/plural agreement. */
    private fun measure(
        match: MatchResult,
        context: SpeechContext,
        preceding: String,
    ): String? {
        val value = match.groupValues[1]
        val unit = match.groupValues[2].trimStart()
        if (unit in lengthOnlyUnits && !lengthPrecedingPattern.containsMatchIn(preceding)) return null
        return measureValue(value, context)?.let { spoken ->
            val names = units.getValue(unit)
            val amount = if (value.startsWith('−')) spoken.replaceFirst("negative", "minus") else spoken
            "$amount ${if (EnglishNumbers.canonical(value, context) == "1") names.first else names.second}"
        }
    }

    /** Formats a numeric, vulgar-half, or en-dash range measurement value. */
    private fun measureValue(
        value: String,
        context: SpeechContext,
    ): String? =
        when {
            value.endsWith('½') -> EnglishNumbers.number(value.dropLast(1), context)?.let { "$it and a half" }
            '–' in value -> {
                val readings = value.split('–').map { EnglishNumbers.number(it, context) }
                if (readings.any { it == null }) null else readings.joinToString(" to ")
            }
            else -> EnglishNumbers.number(value, context, allowAmbiguous = true)
        }

    private const val CONTEXT_LOOKBEHIND = 32
    private const val MAX_TOKEN_DIGITS = 48
    private const val MAX_EXPONENT = 100
    private const val MAX_ORDINAL = 9999
}

private object ScaledCurrencySpeech {
    private const val NUM = "[+−-]?[0-9]+(?:[.,][0-9]+)*+"
    private val scaledPattern = Regex("^(\\()?(-?)([$£€¥])($NUM)([kKmMbBtT])(/mo)?(\\))?$")
    private val currencyPlurals = mapOf("$" to "dollars", "£" to "pounds", "€" to "euros", "¥" to "yen")
    private val scaleWords = mapOf("k" to "thousand", "m" to "million", "b" to "billion", "t" to "trillion")

    /** Recognizes compact scaled currency expressions like `$50k` and `$2.5M`. */
    @Suppress("MagicNumber")
    fun recognize(
        token: String,
        context: SpeechContext,
    ): String? {
        val match = scaledPattern.matchEntire(token) ?: return null
        val number = EnglishNumbers.number(match.groupValues[4], context)
        val currency = currencyPlurals[match.groupValues[3]]
        val scale = scaleWords[match.groupValues[5].lowercase(Locale.ROOT)]
        return if (number == null || currency == null || scale == null) {
            null
        } else {
            val negative =
                match.groupValues[2].isNotEmpty() ||
                    match.groupValues[1].isNotEmpty() &&
                    context.semanticHint == SpeechSemanticHint.AccountingAmount
            val perMonth = if (match.groupValues[6].isNotEmpty()) " per month" else ""
            "${if (negative) "negative " else ""}$number $scale $currency$perMonth"
        }
    }
}

internal object FractionSpeech {
    private const val MAX_COMPONENT = 99
    private const val QUARTER_DENOMINATOR = 4

    fun recognize(
        token: String,
        context: SpeechContext,
    ): String? {
        if (context.semanticHint != SpeechSemanticHint.Fraction) return null
        val parts = token.split(' ')
        val fraction = parts.last().split('/')
        val numerator = fraction[0].toIntOrNull()
        val denominator = fraction[1].toIntOrNull()
        return if (numerator in 1..MAX_COMPONENT && denominator in 2..MAX_COMPONENT) {
            val num = requireNotNull(numerator)
            val den = requireNotNull(denominator)
            val count = EnglishNumbers.cardinal(num.toLong())
            val name =
                when (den) {
                    2 -> if (num == 1) "a half" else "$count halves"
                    QUARTER_DENOMINATOR -> "$count ${if (num == 1) "quarter" else "quarters"}"
                    else -> "$count ${EnglishNumbers.ordinal(den)}${if (num == 1) "" else "s"}"
                }
            if (parts.size == 2) "${EnglishNumbers.number(parts[0], context)} and $name" else name
        } else {
            null
        }
    }
}
