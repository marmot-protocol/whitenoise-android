package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class OutgoingSecretDetectorTest {
    // Checksum-valid NIP-19 test vector (32-byte synthetic payload, not a real key).
    private val validChecksumNsec = encodeBech32("nsec", ByteArray(32) { index -> (index + 1).toByte() })

    // Checksum-valid NIP-49 v2 test vector (91-byte synthetic payload = 162 bech32 chars, not a real key).
    private val validChecksumNcryptsec =
        encodeBech32("ncryptsec", ByteArray(91) { index -> ((index + 7) and 0xff).toByte() })
    private val shapeOnlyNsec = "nsec1" + "q".repeat(58)
    private val shapeOnlyNcryptsec = "ncryptsec1" + "q".repeat(152)
    private val sampleNpub = "npub1" + "a".repeat(58)

    /** Verifies checksum-valid and shape-matching nsec keys across case and nostr: URI forms. */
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

    /** A key is found wherever it sits in a very long draft, after digits and near misses (#6461). */
    @Test
    fun detectsAKeyAnywhereInAVeryLongDraft() {
        val filler = "nse1 11 sec1 " + "x".repeat(75_000)
        assertNull(OutgoingSecretDetector.detect(filler))
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect("$filler $validChecksumNsec"))
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect("$validChecksumNsec $filler"))
        assertEquals(
            OutgoingSecretKind.EncryptedPrivateKey,
            OutgoingSecretDetector.detect("$filler ${validChecksumNcryptsec.uppercase()}"),
        )
    }

    /** Table-driven guard: checksum-valid nsec and ncryptsec are detected in every boundary context. */
    @Test
    fun detectsChecksumValidNsecAndNcryptsecAcrossAllBoundaryCharacterClasses() {
        assertNotNull(NostrBech32Codec.decode(validChecksumNcryptsec))
        assertEquals(162, validChecksumNcryptsec.length)
        val cases =
            listOf(
                OutgoingSecretKind.PrivateKey to validChecksumNsec,
                OutgoingSecretKind.EncryptedPrivateKey to validChecksumNcryptsec,
            )
        for ((expectedKind, key) in cases) {
            val contexts =
                listOf(
                    "start-alone" to key,
                    "start-before-space" to "$key rest",
                    "end-after-space" to "prefix $key",
                    "after-letter" to "key$key",
                    "before-letter" to "${key}thanks",
                    "between-letters" to "x${key}y",
                    "after-digit" to "1$key",
                    "before-digit" to "${key}9",
                    "between-digits" to "4${key}2",
                    "after-punctuation" to "($key)",
                    "before-punctuation" to "$key,",
                    "url-query" to "https://example.com/import?k=$key",
                    "backticks" to "`$key`",
                    "whitespace-wrapped" to "\n\t$key\t\n",
                    "nostr-uri-lower" to "nostr:$key",
                    "nostr-uri-upper" to "NOSTR:${key.uppercase()}",
                    "nostr-uri-glued-after-word" to "send nostr:${key}now",
                )
            for ((label, input) in contexts) {
                assertEquals(
                    "Expected $expectedKind for $label",
                    expectedKind,
                    OutgoingSecretDetector.detect(input),
                )
            }
        }
    }

    /** Verifies encrypted ncryptsec detection and that plaintext nsec takes priority when both appear. */
    @Test
    fun detectsNcryptsecAndPrioritizesPlaintextNsec() {
        assertEquals(OutgoingSecretKind.EncryptedPrivateKey, OutgoingSecretDetector.detect(shapeOnlyNcryptsec))
        assertEquals(
            OutgoingSecretKind.EncryptedPrivateKey,
            OutgoingSecretDetector.detect("Backup: nostr:$shapeOnlyNcryptsec"),
        )
        assertEquals(
            OutgoingSecretKind.EncryptedPrivateKey,
            OutgoingSecretDetector.detect(shapeOnlyNcryptsec.uppercase()),
        )
        assertEquals(
            OutgoingSecretKind.PrivateKey,
            OutgoingSecretDetector.detect("$validChecksumNcryptsec and $validChecksumNsec"),
        )
    }

    /** Verifies public identifiers, ordinary prose, malformed keys, and glued invalid-checksum shapes are ignored. */
    @Test
    fun ignoresPublicIdentifiersOrdinaryProseAndMalformedTokens() {
        assertNull(OutgoingSecretDetector.detect(""))
        assertNull(OutgoingSecretDetector.detect("   "))
        assertNull(OutgoingSecretDetector.detect("Hey, can we meet at the coffee shop around three thirty today?"))
        assertNull(OutgoingSecretDetector.detect(sampleNpub))
        assertNull(OutgoingSecretDetector.detect("nostr:$sampleNpub"))
        assertNull(OutgoingSecretDetector.detect("https://example.com/builds/" + "a1".repeat(32)))
        assertNull(OutgoingSecretDetector.detect("c3".repeat(64)))
        assertNull(OutgoingSecretDetector.detect("nprofile1" + "q".repeat(70)))
        assertNull(OutgoingSecretDetector.detect("nevent1" + "q".repeat(70)))
        assertNull(OutgoingSecretDetector.detect("note1" + "q".repeat(58)))
        // Too short or invalid bech32 characters ('b', 'i', 'o').
        assertNull(OutgoingSecretDetector.detect("nsec1short"))
        assertNull(OutgoingSecretDetector.detect("nsec1" + "b".repeat(58)))
        assertNull(OutgoingSecretDetector.detect("ncryptsec1short"))
        assertNull(OutgoingSecretDetector.detect("ncryptsec1" + "i".repeat(80)))
        // Invalid-checksum shape-only tokens glued to alphanumeric characters or over-length are ignored.
        assertNull(OutgoingSecretDetector.detect("x$shapeOnlyNsec"))
        assertNull(OutgoingSecretDetector.detect("${shapeOnlyNsec}extra"))
        assertNull(OutgoingSecretDetector.detect("x$shapeOnlyNcryptsec"))
        assertNull(OutgoingSecretDetector.detect("${shapeOnlyNcryptsec}b"))
        assertNull(OutgoingSecretDetector.detect("${shapeOnlyNcryptsec}1"))
        assertNull(OutgoingSecretDetector.detect("ncryptsec1" + "q".repeat(301)))
    }

    /** Verifies stripSecrets removes detected keys while preserving surrounding text and glued non-key text. */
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
            OutgoingSecretDetector.stripSecrets("Thanks $validChecksumNcryptsec"),
        )
        assertEquals(
            "hello world",
            OutgoingSecretDetector.stripSecrets("hello $validChecksumNsec $validChecksumNcryptsec world"),
        )
        assertEquals(
            "prefixsuffix",
            OutgoingSecretDetector.stripSecrets("prefix${validChecksumNsec}suffix"),
        )
        assertEquals(
            "prefixthanks",
            OutgoingSecretDetector.stripSecrets("prefix${validChecksumNcryptsec}thanks"),
        )
        val mixed = "Line one: nostr:$validChecksumNsec\nLine two: $validChecksumNcryptsec done"
        val cleaned = OutgoingSecretDetector.stripSecrets(mixed)
        assertNull(OutgoingSecretDetector.detect(cleaned))
        assertEquals("Line one:\nLine two: done", cleaned)
    }

    /** Verifies stripSecrets collapses spaces only at removal seams and preserves indentation on untouched lines. */
    @Test
    fun stripSecretsPreservesIndentationAndSpacesInUntouchedLines() {
        val draft =
            "    fun  keepIndent() {\n" +
                "        val  x = 1\n" +
                "    }\n" +
                "My key: $validChecksumNsec\n" +
                "  trailing  spaces  kept"
        val expected =
            "    fun  keepIndent() {\n" +
                "        val  x = 1\n" +
                "    }\n" +
                "My key:\n" +
                "  trailing  spaces  kept"
        assertEquals(expected, OutgoingSecretDetector.stripSecrets(draft))
    }

    /** Verifies text without detected secrets is returned untouched. */
    @Test
    fun leavesSafeTextUnchangedWhenStripping() {
        val safe = "Check my profile: nostr:$sampleNpub"
        assertEquals(safe, OutgoingSecretDetector.stripSecrets(safe))
    }

    /** Guard against rejected overlapping candidates skipping a real key that begins inside them. */
    @Test
    fun detectsAndStripsValidKeyAfterRejectedOverlappingPrefix() {
        val nsecDecoyPrefix = "nsec1" + "q".repeat(54)
        val hiddenNsec = "$nsecDecoyPrefix$validChecksumNsec"
        assertEquals(OutgoingSecretKind.PrivateKey, OutgoingSecretDetector.detect(hiddenNsec))
        assertEquals(nsecDecoyPrefix, OutgoingSecretDetector.stripSecrets(hiddenNsec))

        val ncryptsecDecoyPrefix = "ncryptsec1" + "q".repeat(50)
        val hiddenNcryptsec = "$ncryptsecDecoyPrefix$validChecksumNcryptsec"
        assertEquals(OutgoingSecretKind.EncryptedPrivateKey, OutgoingSecretDetector.detect(hiddenNcryptsec))
        assertEquals(ncryptsecDecoyPrefix, OutgoingSecretDetector.stripSecrets(hiddenNcryptsec))
    }

    /** Encodes a synthetic Bech32 payload with a valid checksum for test fixtures. */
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

    /** Computes the 6-symbol Bech32 checksum for [hrp] and 5-bit [data]. */
    private fun createChecksum(
        hrp: String,
        data: List<Int>,
    ): List<Int> {
        val expanded = hrp.map { it.code shr 5 } + listOf(0) + hrp.map { it.code and 31 }
        val polymod = polymod(expanded + data + List(6) { 0 }) xor 1
        return (0 until 6).map { index -> (polymod ushr (5 * (5 - index))) and 31 }
    }

    /** Evaluates the Bech32 generator polynomial over 5-bit [values]. */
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
