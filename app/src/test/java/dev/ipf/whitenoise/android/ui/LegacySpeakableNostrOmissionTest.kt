package dev.ipf.whitenoise.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies legacy plain-text speech projection omits raw Nostr bech32 tokens while preserving surrounding spans. */
class LegacySpeakableNostrOmissionTest {
    /** Verifies raw npub and nostr:nevent tokens are omitted from legacy speakable text without breaking mapping. */
    @Test
    fun legacyProjectionOmitsRawNostrBech32TokensAndKeepsSurroundingSpans() {
        val fakeNpub = "npub1" + "q".repeat(54) + "a2c4"
        val fakeNevent = "nostr:nevent1" + "p".repeat(50) + "z8k2"
        val source = "Ping $fakeNpub about $fakeNevent now."

        val projection = legacyTextToSpeakableProjection(source)

        assertEquals("Ping about now.", projection.text)
        assertFalse(projection.text.contains("npub1"))
        assertFalse(projection.text.contains("nevent1"))
        assertTrue(projection.spans.any { it.leafId == "plain" && it.visibleStart == 0 && it.visibleEnd == 4 })
        assertTrue(
            projection.spans.any {
                it.leafId == "plain" && it.visibleStart == source.indexOf("now.") && it.visibleEnd == source.length
            },
        )
    }
}
