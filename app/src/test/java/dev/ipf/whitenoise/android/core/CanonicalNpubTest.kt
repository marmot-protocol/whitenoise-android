package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exact NIP-19 encoding and round-trip checks for [canonicalNpubFromHex]. */
class CanonicalNpubTest {
    /** Matches the NIP-19 specification test vector exactly. */
    @Test fun encodesKnownNip19Vector() {
        val hex = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        val expected = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        val encoded = canonicalNpubFromHex(hex)
        assertEquals(expected, encoded)
        assertTrue(isCanonicalNpub(encoded!!))
        assertEquals(hex, canonicalNpubHex(encoded))
    }

    /** Normalizes surrounding whitespace and uppercase hex and round-trips through [canonicalNpubHex]. */
    @Test fun roundTripsNormalizedHexKeys() {
        val hex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"
        val encoded = canonicalNpubFromHex("  ${hex.uppercase()} \n")
        assertEquals(hex, canonicalNpubHex(encoded!!))
        assertEquals(encoded, canonicalNpubFromHex(hex))
    }

    /** Malformed hex inputs return null rather than emitting an invalid bech32 string. */
    @Test fun rejectsMalformedHexInputs() {
        assertNull(canonicalNpubFromHex(""))
        assertNull(canonicalNpubFromHex("3bf0c63f"))
        assertNull(canonicalNpubFromHex("a".repeat(63)))
        assertNull(canonicalNpubFromHex("a".repeat(65)))
        assertNull(canonicalNpubFromHex("g".repeat(64)))
        assertNull(canonicalNpubFromHex("npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"))
    }
}
