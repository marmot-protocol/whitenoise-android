package dev.ipf.whitenoise.android.ui.conversation.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Pins bidi, invisible-format, tag-char, control, and combining-mark sanitization on Nostr card fields/excerpts. */
class NostrEventTextSanitizerTest {
    @Test
    fun safeFieldAndSafeExcerptStripBidiInvisibleTagsControlsAndCombiningFloods() {
        val zalgo = "e" + "\u0301".repeat(25)
        val expectedZalgo = "e" + "\u0301".repeat(4)
        val raw = "  Hello\u202E\u2066\u200B\uFEFF\u00AD\u0007\uDB40\uDC01\nWorld\t$zalgo  "

        val field = raw.safeField()
        val excerpt = raw.safeExcerpt()
        val body = raw.safeReaderBody()

        val expected = "Hello\nWorld\t$expectedZalgo"
        assertEquals(expected, field)
        assertEquals(expected, excerpt)
        assertEquals(expected, body)
        assertFalse('\u202E' in field)
        assertFalse('\u200B' in excerpt)
    }

    @Test
    fun safeFieldAndSafeExcerptRespectCodePointCapsWithoutSplittingSurrogates() {
        val emoji = "\uD83D\uDE80"
        assertEquals(emoji.repeat(160), emoji.repeat(200).safeField())
        assertEquals(emoji.repeat(420), emoji.repeat(500).safeExcerpt())
    }
}
