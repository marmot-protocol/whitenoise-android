package dev.ipf.whitenoise.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies legacy plain-text speech projection omits raw Nostr bech32 tokens while preserving surrounding spans. */
class LegacySpeakableNostrOmissionTest {
    /** Verifies raw npub and nostr:nevent tokens are omitted while keeping surrounding non-overlapping spans. */
    @Test
    fun legacyProjectionOmitsRawNostrBech32TokensAndKeepsSurroundingSpans() {
        val fakeNpub = "npub1" + "q".repeat(54) + "a2c4"
        val fakeNevent = "Nostr:nevent1" + "p".repeat(50) + "z8k2"
        val source = "Ping $fakeNpub about $fakeNevent now."
        val npubStart = source.indexOf(fakeNpub)
        val npubEnd = npubStart + fakeNpub.length
        val neventStart = source.indexOf(fakeNevent)
        val neventEnd = neventStart + fakeNevent.length

        val projection = legacyTextToSpeakableProjection(source)

        assertEquals("Ping about now.", projection.text)
        assertFalse(projection.text.contains("npub1"))
        assertFalse(projection.text.contains("nevent1"))
        assertTrue(
            projection.spans.any {
                it.leafId == "plain" && it.visibleStart == 0 && it.visibleEnd == "Ping ".length
            },
        )
        assertTrue(
            projection.spans.any {
                it.leafId == "plain" && it.visibleStart == source.indexOf("now.") && it.visibleEnd == source.length
            },
        )
        assertTrue(projection.spans.none { it.visibleStart < npubEnd && it.visibleEnd > npubStart })
        assertTrue(projection.spans.none { it.visibleStart < neventEnd && it.visibleEnd > neventStart })
    }

    /** Verifies word-prefixed `my_nostr:npub1...` is not stripped mid-word while standalone `Nostr:npub1...` is. */
    @Test
    fun legacyProjectionDoesNotStripMidWordNostrPrefix() {
        val fakeNpub = "npub1" + "q".repeat(54) + "a2c4"
        val source = "Keep my_nostr:$fakeNpub intact."

        val projection = legacyTextToSpeakableProjection(source)

        assertTrue(projection.text.contains("my_nostr:$fakeNpub"))
    }
}
