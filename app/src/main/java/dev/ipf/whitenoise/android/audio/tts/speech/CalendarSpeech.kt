package dev.ipf.whitenoise.android.audio.tts.speech

import java.time.LocalDate
import java.time.temporal.IsoFields
import java.util.Locale

internal object CalendarSpeech {
    private const val MONTHS_PER_YEAR = 12
    private const val DAYS_PER_WEEK = 7
    private const val LAST_ISO_WEEK_DAY = 28
    private const val MONTH_ABBREVIATION_LENGTH = 3
    private val months =
        listOf(
            "January",
            "February",
            "March",
            "April",
            "May",
            "June",
            "July",
            "August",
            "September",
            "October",
            "November",
            "December",
        )
    private val weekdays = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

    private fun date(
        year: Int,
        month: Int,
        day: Int,
    ): String? =
        runCatching {
            LocalDate.of(year, month, day)
        }.getOrNull()?.let { "${months[month - 1]} ${EnglishNumbers.ordinal(day)}, ${EnglishNumbers.year(year)}" }

    private val isoDatePattern = Regex("([0-9]{4})-([0-9]{2})-([0-9]{2})(?:T(.+))?")
    private val weekDatePattern = Regex("([0-9]{4})-W([0-9]+)-([0-9]+)")
    private val numericDatePattern = Regex("([0-9]{1,2})[/.]([0-9]{1,2})[/.]([0-9]{2}|[0-9]{4})")
    private val monthFirstDatePattern =
        Regex("([A-Za-z]+) ([0-9]{1,2})(?:st|nd|rd|th)?(?:[–-]([0-9]{1,2}))?,? ([0-9]{4})")
    private val dayFirstDatePattern = Regex("([0-9]{1,2}) ([A-Za-z]+) ([0-9]{4})")
    private val partialDatePattern = Regex("([0-9]{4})-([0-9]{2,3})")

    fun recognize(
        token: String,
        context: SpeechContext,
    ): String? =
        isoDatePattern.matchEntire(token)?.let(::isoDate)
            ?: weekDatePattern.matchEntire(token)?.let(::weekDate)
            ?: numericDatePattern.matchEntire(token)?.let { numericDate(it, context) }
            ?: monthFirstDatePattern.matchEntire(token)?.let(::monthFirstDate)
            ?: dayFirstDatePattern.matchEntire(token)?.let(::dayFirstDate)
            ?: partialDatePattern.matchEntire(token)?.let { partialDate(it, context) }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun isoDate(match: MatchResult): String? {
        val day =
            date(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
                ?: return null
        return if (match.groupValues[4].isEmpty()) day else ClockSpeech.dateTime(day, match.groupValues[4])
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun weekDate(match: MatchResult): String? {
        val year = match.groupValues[1].toInt()
        val week = match.groupValues[2].toIntOrNull()
        val day = match.groupValues[3].toIntOrNull()
        val maxWeek = LocalDate.of(year, MONTHS_PER_YEAR, LAST_ISO_WEEK_DAY).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        return if (week in 1..maxWeek &&
            day in 1..DAYS_PER_WEEK
        ) {
            "${weekdays[
                requireNotNull(
                    day,
                ) - 1,
            ]} of week ${EnglishNumbers.cardinal(requireNotNull(week).toLong())}, ${EnglishNumbers.year(year)}"
        } else {
            null
        }
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun numericDate(
        match: MatchResult,
        context: SpeechContext,
    ): String? {
        val a = match.groupValues[1].toInt()
        val b = match.groupValues[2].toInt()
        val year = match.groupValues[3].toInt()
        val token = match.value
        val shortYear = match.groupValues[3].length == 2
        val us = context.sourceFormatLocale?.country == "US"
        val explicit = context.sourceFormatLocale != null
        val ambiguous = !explicit && a <= MONTHS_PER_YEAR && b <= MONTHS_PER_YEAR
        return when {
            shortYear || ambiguous -> EnglishNumbers.digits(token)
            us || !explicit && b > MONTHS_PER_YEAR -> date(year, a, b)
            else -> date(year, b, a)
        }
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun monthFirstDate(match: MatchResult): String? {
        val month = month(match.groupValues[1]) ?: return null
        val year = match.groupValues[4].toInt()
        return date(year, month, match.groupValues[2].toInt())?.let { first ->
            if (match.groupValues[3].isEmpty()) first else dateRange(match, year, month, first)
        }
    }

    private fun dateRange(
        match: MatchResult,
        year: Int,
        month: Int,
        first: String,
    ): String? {
        val end = match.groupValues[3].toInt()
        if (date(year, month, end) == null || end < match.groupValues[2].toInt()) return null
        return first.substringBefore(',') + " through ${EnglishNumbers.ordinal(end)}, ${EnglishNumbers.year(year)}"
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun dayFirstDate(match: MatchResult): String? {
        return date(
            match.groupValues[3].toInt(),
            month(match.groupValues[2]) ?: return null,
            match.groupValues[1].toInt(),
        )
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    private fun partialDate(
        match: MatchResult,
        context: SpeechContext,
    ): String? {
        val year = match.groupValues[1].toInt()
        val field = match.groupValues[2].toInt()
        return when (context.semanticHint) {
            SpeechSemanticHint.YearMonth ->
                if (field in 1..MONTHS_PER_YEAR) "${months[field - 1]} ${EnglishNumbers.year(year)}" else null
            SpeechSemanticHint.OrdinalDate ->
                runCatching { LocalDate.ofYearDay(year, field) }
                    .getOrNull()
                    ?.let { date(year, it.monthValue, it.dayOfMonth) }
            else -> null
        }
    }

    private fun month(value: String): Int? =
        months
            .indexOfFirst {
                it.equals(value, true) ||
                    it.take(MONTH_ABBREVIATION_LENGTH).equals(value.take(MONTH_ABBREVIATION_LENGTH), true)
            }.takeIf {
                it >=
                    0
            }?.plus(1)
}

internal object ClockSpeech {
    private const val OFFSET_HOUR_END = 3
    private const val OFFSET_MINUTE_START = 4
    private const val MAX_OFFSET_HOURS = 18
    private const val MAX_CLOCK_COMPONENT = 59
    private const val MAX_CLOCK_HOUR = 23
    private const val HALF_DAY_HOURS = 12
    private const val TWO_DIGIT_MINUTE = 10
    private const val MAX_FRACTION_DIGITS = 9

    private val zonePattern = Regex("(Z|[+-][0-9]{2}:[0-9]{2})$")
    private val clockPattern =
        Regex("([0-9]{1,2}):([0-9]{2})(?::([0-9]{2})(?:\\.([0-9]+))?)?(?: ?([ap])\\.m\\.| ?([AP])M)?")
    private val durationPattern = Regex("PT(?:([0-9]{1,6})H)?(?:([0-9]{1,6})M)?(?:([0-9]{1,6})S)?")
    private val durationUnits = listOf("hour", "minute", "second")

    fun dateTime(
        day: String,
        time: String,
    ): String? {
        val zone = zonePattern.find(time)
        val body = if (zone == null) time else time.substring(0, zone.range.first)
        val reading = clock(body, false) ?: return null
        return zoneWords(zone?.value)?.let { "$day at $reading$it" }
    }

    private fun zoneWords(zone: String?): String? =
        when (zone) {
            null -> ""
            "Z" -> " UTC"
            else -> offsetWords(zone)
        }

    private fun offsetWords(zone: String): String? {
        val hours = zone.substring(1, OFFSET_HOUR_END).toInt()
        val minutes = zone.substring(OFFSET_MINUTE_START).toInt()
        val beyondMaximum = hours > MAX_OFFSET_HOURS || hours == MAX_OFFSET_HOURS && minutes != 0
        return if (beyondMaximum || minutes > MAX_CLOCK_COMPONENT) {
            null
        } else {
            val sign = if (zone.startsWith('-')) "minus" else "plus"
            " $sign ${EnglishNumbers.cardinal(hours.toLong())} hours " +
                "${EnglishNumbers.cardinal(minutes.toLong())} minutes"
        }
    }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    fun clock(
        token: String,
        duration: Boolean,
    ): String? {
        val match = clockPattern.matchEntire(token) ?: return null
        val hour = match.groupValues[1].toInt()
        val minute = match.groupValues[2].toInt()
        val seconds = match.groupValues[3].toIntOrNull()
        val fraction = match.groupValues[4]
        val meridiem = match.groupValues[5].ifEmpty { match.groupValues[6] }.lowercase()
        val invalidComponents = minute > MAX_CLOCK_COMPONENT || (seconds ?: 0) > MAX_CLOCK_COMPONENT
        return when {
            invalidComponents || fraction.length > MAX_FRACTION_DIGITS -> null
            duration -> durationWords(hour, minute, seconds)
            hour > MAX_CLOCK_HOUR || meridiem.isNotEmpty() && hour !in 1..HALF_DAY_HOURS -> null
            else -> clockWords(hour, minute, seconds, fraction, meridiem)
        }
    }

    private fun durationWords(
        hour: Int,
        minute: Int,
        seconds: Int?,
    ): String {
        val components =
            listOfNotNull(
                hour.takeIf { it != 0 }?.let { it to "hour" },
                minute.takeIf { it != 0 }?.let { it to "minute" },
                seconds?.takeIf { it != 0 }?.let { it to "second" },
            )
        return components
            .joinToString(" ") { (n, unit) ->
                "${EnglishNumbers.cardinal(n.toLong())} $unit${if (n == 1) "" else "s"}"
            }.ifEmpty { "zero seconds" }
    }

    /** Formats validated clock components into natural English speech, avoiding "oh zero" on whole hours. */
    private fun clockWords(
        hour: Int,
        minute: Int,
        seconds: Int?,
        fraction: String,
        meridiem: String,
    ): String {
        val special = if (minute == 0 && seconds == null) specialHour(hour, meridiem) else null
        val hourWords = EnglishNumbers.cardinal(hour.toLong())
        val meridiemWords = if (meridiem.isEmpty()) "" else " ${meridiem.uppercase(Locale.ROOT)} M"
        val minutePart = minuteWords(hour, minute, seconds, meridiem)
        return special ?: (hourWords + minutePart + secondsWords(seconds, fraction) + meridiemWords)
    }

    /** Formats the minute segment of a spoken clock time, handling whole hours with and without AM/PM. */
    private fun minuteWords(
        hour: Int,
        minute: Int,
        seconds: Int?,
        meridiem: String,
    ): String =
        when {
            minute == 0 && seconds == null && meridiem.isNotEmpty() -> ""
            minute == 0 && seconds == null && hour <= HALF_DAY_HOURS -> " o'clock"
            minute == 0 && seconds == null -> " hundred"
            minute == 0 -> " zero zero"
            minute < TWO_DIGIT_MINUTE -> " oh ${EnglishNumbers.cardinal(minute.toLong())}"
            else -> " ${EnglishNumbers.cardinal(minute.toLong())}"
        }

    private fun specialHour(
        hour: Int,
        meridiem: String,
    ): String? =
        when {
            hour == 0 || hour == HALF_DAY_HOURS && meridiem == "a" -> "midnight"
            hour == HALF_DAY_HOURS && meridiem == "p" -> "noon"
            else -> null
        }

    private fun secondsWords(
        seconds: Int?,
        fraction: String,
    ): String =
        if (seconds == null) {
            ""
        } else {
            val fractional = if (fraction.isEmpty()) "" else " point ${EnglishNumbers.digits(fraction)}"
            " and ${EnglishNumbers.cardinal(seconds.toLong())}$fractional seconds"
        }

    // Numeric indices refer to the fixed capture groups in this grammar.
    @Suppress("MagicNumber")
    fun duration(token: String): String? {
        val match = durationPattern.matchEntire(token) ?: return null
        return (1..3)
            .mapNotNull { index ->
                match.groupValues[index].toLongOrNull()?.let { n ->
                    "${EnglishNumbers.cardinal(
                        n,
                    )} ${durationUnits[index - 1]}${if (n == 1L) "" else "s"}"
                }
            }.joinToString(" ")
            .takeIf { it.isNotEmpty() }
    }
}
