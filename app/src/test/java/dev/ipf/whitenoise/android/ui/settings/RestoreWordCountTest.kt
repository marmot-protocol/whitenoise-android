package dev.ipf.whitenoise.android.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant gate: the Restore history form accepts current 24-word and legacy 12-word phrases only. */
class RestoreWordCountTest {
    private fun words(count: Int) = (1..count).joinToString(" ") { "word$it" }

    @Test fun acceptsCurrentAndLegacyCounts() {
        assertTrue(hasRestorableWordCount(words(24)))
        assertTrue(hasRestorableWordCount(words(12)))
        assertTrue(hasRestorableWordCount("  ${words(24).replace(" ", "\n ")}  "))
    }

    @Test fun rejectsOtherCounts() {
        for (count in listOf(0, 1, 11, 13, 18, 23, 25)) {
            assertFalse("$count words", hasRestorableWordCount(words(count)))
        }
        assertFalse(hasRestorableWordCount("   "))
    }
}
