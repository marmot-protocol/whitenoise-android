package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OutgoingSecretDetectorTest {
    // Checksum-valid NIP-19 test vector (all-zero 32-byte payload, not a real key).
    private val validChecksumNsec = encodeBech32("nsec", ByteArray(32) { index -> (index + 1).toByte() })
    private val shapeOnlyNsec = "nsec1" + "q".repeat(58)
    private val sampleNcryptsec = "ncryptsec1" + "q".repeat(152)
    private val sampleNpub = "npub1" + "a".repeat(58)

    @Test
    fun detectsChecksumValidAndShapeMatchingNsec() {
        assertNotNull(NostrBech32Codec.decode(validChecksumNsec))
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect(validChecksumNsec))
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect(shapeOnlyNsec))
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect("nostr:$validChecksumNsec"))
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("NOSTR:${validChecksumNsec.uppercase()}"),
        )
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("Nsec1" + validChecksumNsec.drop(5)),
        )
    }

    @Test
    fun detectsNsecEmbeddedInProsePunctuationAndUrls() {
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("Here is my key: `$validChecksumNsec` please help"),
        )
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("https://example.com/import?key=$validChecksumNsec"),
        )
        // Checksum-valid nsec glued directly to following text without whitespace is still caught.
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("${validChecksumNsec}thanks"),
        )
    }

    @Test
    fun detectsNcryptsecAndPrioritizesPlaintextNsec() {
        assertEquals(OutgoingSecretKind.EncryptedPrivateKey, OutgoingSecretDetector.detect(sampleNcryptsec))
        assertEquals(
            OutgoingSecretKind.EncryptedPrivateKey,
            OutgoingSecretDetector.detect("Backup: nostr:$sampleNcryptsec"),
        )
        assertEquals(
            OutgoingSecretKind.EncryptedPrivateKey,
            OutgoingSecretDetector.detect(sampleNcryptsec.uppercase()),
        )
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("$sampleNcryptsec and $validChecksumNsec"),
        )
    }

    @Test
    fun ignoresPublicIdentifiersOrdinaryProseAndMalformedTokens() {
        assertNull(OutgoingSecretDetector.detect(""))
        assertNull(OutgoingSecretDetector.detect("   "))
        assertNull(OutgoingSecretDetector.detect("Hey, can we meet at the coffee shop around three thirty today?"))
        assertNull(OutgoingSecretDetector.detect(sampleNpub))
        assertNull(OutgoingSecretDetector.detect("nostr:$sampleNpub"))
        assertNull(OutgoingSecretDetector.detect("nprofile1" + "q".repeat(70)))
        assertNull(OutgoingSecretDetector.detect("nevent1" + "q".repeat(70)))
        assertNull(OutgoingSecretDetector.detect("note1" + "q".repeat(58)))
        // Too short or invalid bech32 characters ('b', 'i', 'o').
        assertNull(OutgoingSecretDetector.detect("nsec1short"))
        assertNull(OutgoingSecretDetector.detect("nsec1" + "b".repeat(58)))
        assertNull(OutgoingSecretDetector.detect("ncryptsec1short"))
        assertNull(OutgoingSecretDetector.detect("ncryptsec1" + "i".repeat(80)))
        // Preceded by alphanumeric or shape-only token with extra trailing alphanumeric characters.
        assertNull(OutgoingSecretDetector.detect("x$validChecksumNsec"))
        assertNull(OutgoingSecretDetector.detect("${shapeOnlyNsec}extra"))
    }

    @Test
    fun stripsSecretsWhilePreservingSurroundingMessageText() {
        assertEquals("", OutgoingSecretDetector.stripSecrets(validChecksumNsec))
        assertEquals("", OutgoingSecretDetector.stripSecrets("  nostr:$validChecksumNsec  "))
        assertEquals(
            "Please help me sign in",
            OutgoingSecretDetector.stripSecrets("Please help $validChecksumNsec me sign in"),
        )
        assertEquals(
            "Thanks",
            OutgoingSecretDetector.stripSecrets("Thanks $sampleNcryptsec"),
        )
        assertEquals(
            "hello world",
            OutgoingSecretDetector.stripSecrets("hello $validChecksumNsec $sampleNcryptsec world"),
        )
        // Stripped output never still triggers detection.
        val mixed = "Line one: nostr:$validChecksumNsec\nLine two: $sampleNcryptsec done"
        val cleaned = OutgoingSecretDetector.stripSecrets(mixed)
        assertNull(OutgoingSecretDetector.detect(cleaned))
        assertEquals("Line one:\nLine two: done", cleaned)
    }

    @Test
    fun leavesSafeTextUnchangedWhenStripping() {
        val safe = "Check my profile: nostr:$sampleNpub"
        assertEquals(safe, OutgoingSecretDetector.stripSecrets(safe))
    }

    private fun encodeBech32(
        hrp: String,
        payload: ByteArray,
    ): String {
        val data =
            requireNotNull(
                NostrBech32Codec.convertBits(
                    values = payload.map { it.toInt() and 0xff },
                    fromBits = 8,
                    toBits = 5,
                    pad = true,
                ),
            )
        val checksum = createChecksum(hrp, data)
        val encoded = (data + checksum).joinToString("") { BECH32_CHARSET[it].toString() }
        return "${hrp}1$encoded"
    }

    private fun createChecksum(
        hrp: String,
        data: List<Int>,
    ): List<Int> {
        val expanded = hrp.map { it.code shr 5 } + listOf(0) + hrp.map { it.code and 31 }
        val polymod = polymod(expanded + data + List(6) { 0 }) xor 1
        return (0 until 6).map { index -> (polymod ushr (5 * (5 - index))) and 31 }
    }

    private fun polymod(values: List<Int>): Int {
        val generators = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var checksum = 1
        for (value in values) {
            val top = checksum ushr 25
            checksum = ((checksum and 0x1ffffff) shl 5) xor value
            for (index in generators.indices) {
                if (((top ushr index) and 1) != 0) checksum = checksum xor generators[index]
            }
        }
        return checksum
    }

    private companion object {
        const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    }
}
