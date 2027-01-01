package dev.ipf.whitenoise.android.audio.tts.speech

import org.junit.Assert.assertEquals
import org.junit.Test

/** [scanAll] finds exactly what Kotlin's findAll finds, so Read Aloud can use it in place of findAll. */
class TextMatchTest {
    /** Verifies scanAll returns findAll's ranges and text, empty matches, anchors and lookbehind included. */
    @Test
    fun scanAllFindsWhatFindAllFinds() {
        val patterns =
            listOf(
                Regex("\\S+"),
                Regex("[^\\r\\n]"),
                Regex("a*"),
                Regex("(?<=a)b"),
                Regex("^|$"),
                Regex("\\b"),
            )
        val inputs = listOf("", "a", "ab ab  b", "aab\nb", "x 😀 y", " -> a -> b ")
        for (regex in patterns) {
            for (input in inputs) {
                val expected = regex.findAll(input).map { it.range to it.value }.toList()
                val actual = regex.scanAll(input).map { it.range to it.value }.toList()
                assertEquals("$regex on \"$input\"", expected, actual)
            }
        }
    }
}
