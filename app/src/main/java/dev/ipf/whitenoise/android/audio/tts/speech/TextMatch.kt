package dev.ipf.whitenoise.android.audio.tts.speech

/** One match found by [scanAll]: the range of the input it covers. */
internal class TextMatch(
    private val input: CharSequence,
    val range: IntRange,
) {
    /** The matched text, read from the input when asked for. */
    val value: String get() = input.subSequence(range.first, range.last + 1).toString()
}

/**
 * Every match of this pattern in [input], in order, found by one [java.util.regex.Matcher].
 *
 * Read Aloud and the emoji shortcode scan read text with this, never with [Regex.findAll]. Kotlin's findAll starts a
 * new Matcher for each match after the first, and on Android every Matcher keeps a native copy of the whole input until
 * it is collected. A long message with many matches then cost time that grew with its length times its match count, and
 * a caller that kept the matches held that much memory, enough to exhaust a phone at the speakable-text cap or on a
 * text file.
 */
internal fun Regex.scanAll(input: CharSequence): Sequence<TextMatch> =
    sequence {
        val matcher = toPattern().matcher(input)
        while (matcher.find()) yield(TextMatch(input, matcher.start() until matcher.end()))
    }
