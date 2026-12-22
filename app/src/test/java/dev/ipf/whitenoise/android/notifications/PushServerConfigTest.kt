package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PushServerConfigTest {
    /** Rejects an empty push server pubkey as unconfigured. */
    @Test
    fun emptyPubkeyMakesConfigUnconfigured() {
        assertNull(PushServerConfig.fromRaw(rawPubkey = "", rawRelayHint = "wss://relay.example"))
    }

    /** Rejects a whitespace-only push server pubkey as unconfigured. */
    @Test
    fun whitespaceOnlyPubkeyMakesConfigUnconfigured() {
        assertNull(PushServerConfig.fromRaw(rawPubkey = "   ", rawRelayHint = "wss://relay.example"))
    }

    /** Rejects a null push server pubkey as unconfigured. */
    @Test
    fun nullPubkeyMakesConfigUnconfigured() {
        assertNull(PushServerConfig.fromRaw(rawPubkey = null, rawRelayHint = "wss://relay.example"))
    }

    /** Trims surrounding whitespace from both pubkey and relay hint. */
    @Test
    fun trimsPubkeyAndRelayHint() {
        val config =
            PushServerConfig.fromRaw(
                rawPubkey = "  $VALID_PUBKEY  ",
                rawRelayHint = "  wss://relay.eu.whitenoise.chat  ",
            )
        assertEquals(VALID_PUBKEY, config?.serverPubkeyHex)
        assertEquals("wss://relay.eu.whitenoise.chat", config?.relayHint)
    }

    /** Normalizes an empty relay hint string to null. */
    @Test
    fun emptyRelayHintBecomesNull() {
        val config = PushServerConfig.fromRaw(rawPubkey = VALID_PUBKEY, rawRelayHint = "")
        assertEquals(VALID_PUBKEY, config?.serverPubkeyHex)
        assertNull(config?.relayHint)
    }

    /** Normalizes a whitespace-only relay hint string to null. */
    @Test
    fun whitespaceOnlyRelayHintBecomesNull() {
        val config = PushServerConfig.fromRaw(rawPubkey = VALID_PUBKEY, rawRelayHint = "   ")
        assertNull(config?.relayHint)
    }

    /** Preserves a null relay hint as null. */
    @Test
    fun nullRelayHintIsNull() {
        val config = PushServerConfig.fromRaw(rawPubkey = VALID_PUBKEY, rawRelayHint = null)
        assertEquals(VALID_PUBKEY, config?.serverPubkeyHex)
        assertNull(config?.relayHint)
    }

    /** Rejects a pubkey shorter than 32 bytes (64 hex chars). */
    @Test
    fun pubkeyShorterThanThirtyTwoBytesIsRejected() {
        assertNull(PushServerConfig.fromRaw(rawPubkey = "deadbeef", rawRelayHint = null))
    }

    /** Rejects a pubkey longer than 32 bytes (64 hex chars). */
    @Test
    fun pubkeyLongerThanThirtyTwoBytesIsRejected() {
        assertNull(PushServerConfig.fromRaw(rawPubkey = VALID_PUBKEY + "ff", rawRelayHint = null))
    }

    /** Rejects a 64-character pubkey containing any non-hex character. */
    @Test
    fun pubkeyWithNonHexCharIsRejected() {
        // 64 chars but the 'z' isn't hex — must not register.
        val nonHex = "z3a4996bd18de19f6ac5f6ad42f5f2671eba6e5b739ea9695f07b00b0693fc04"
        assertEquals(64, nonHex.length)
        assertNull(PushServerConfig.fromRaw(rawPubkey = nonHex, rawRelayHint = null))
    }

    /** Normalizes uppercase pubkey hex characters to lowercase. */
    @Test
    fun pubkeyWithUppercaseHexIsNormalizedToLowercase() {
        val mixed = "73A4996BD18DE19F6AC5F6AD42F5F2671EBA6E5B739EA9695F07B00B0693FC04"
        val config = PushServerConfig.fromRaw(rawPubkey = mixed, rawRelayHint = null)
        assertEquals(VALID_PUBKEY, config?.serverPubkeyHex)
    }

    /** Accepts a valid 64-character lowercase hex pubkey with a relay hint. */
    @Test
    fun pubkeyAtExactlySixtyFourHexCharsIsAccepted() {
        val config = PushServerConfig.fromRaw(rawPubkey = VALID_PUBKEY, rawRelayHint = "wss://relay.example")
        assertEquals(VALID_PUBKEY, config?.serverPubkeyHex)
        assertEquals("wss://relay.example", config?.relayHint)
    }

    /** Treats null, empty, and whitespace-only KEM public keys as unset while keeping push configured. */
    @Test
    fun blankNullOrWhitespaceKemKeyLeavesKemUnset() {
        for (rawKem in listOf(null, "", "   ", "\t\n")) {
            val config =
                PushServerConfig.fromRaw(
                    rawPubkey = VALID_PUBKEY,
                    rawRelayHint = "wss://relay.example",
                    rawServerKemPublicKeyHex = rawKem,
                )
            assertNotNull("blank KEM key must keep config valid", config)
            assertNull(config!!.serverKemPublicKeyBytes())
            assertNull(config.serverKemPublicKeyDigestHex)
        }
    }

    /** Decodes a valid 2,432-hex KEM key into 1,216 bytes, normalizes case/whitespace, and checks SHA-256. */
    @Test
    fun validKemKeyDecodesExpectedBytesDigestAndNormalizesCaseAndWhitespace() {
        val lower =
            PushServerConfig.fromRaw(
                rawPubkey = VALID_PUBKEY,
                rawRelayHint = "wss://relay.example",
                rawServerKemPublicKeyHex = VALID_KEM_HEX_8F,
            )
        val upperAndPadded =
            PushServerConfig.fromRaw(
                rawPubkey = VALID_PUBKEY,
                rawRelayHint = "wss://relay.example",
                rawServerKemPublicKeyHex = "  ${VALID_KEM_HEX_8F.uppercase()}  ",
            )
        assertNotNull(lower)
        assertNotNull(upperAndPadded)
        assertEquals(lower, upperAndPadded)
        assertEquals(lower.hashCode(), upperAndPadded.hashCode())

        val expectedBytes = ByteArray(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES) { 0x8f.toByte() }
        assertArrayEquals(expectedBytes, lower!!.serverKemPublicKeyBytes())
        assertArrayEquals(expectedBytes, upperAndPadded!!.serverKemPublicKeyBytes())
        assertEquals(EXPECTED_KEM_8F_SHA256_HEX, lower.serverKemPublicKeyDigestHex)
        assertEquals(EXPECTED_KEM_8F_SHA256_HEX, upperAndPadded.serverKemPublicKeyDigestHex)
    }

    /** Ensures mutating a returned KEM byte array cannot corrupt subsequent reads. */
    @Test
    fun serverKemPublicKeyBytesReturnsFreshDefensiveCopy() {
        val config =
            PushServerConfig.fromRaw(
                rawPubkey = VALID_PUBKEY,
                rawRelayHint = null,
                rawServerKemPublicKeyHex = VALID_KEM_HEX_8F,
            )!!
        val first = config.serverKemPublicKeyBytes()!!
        first.fill(0)
        val second = config.serverKemPublicKeyBytes()!!
        assertEquals(0x8f.toByte(), second[0])
        assertEquals(0x8f.toByte(), second[second.lastIndex])
    }

    /** Fails closed to null whenever a non-blank KEM key string has wrong length or non-ASCII-hex characters. */
    @Test
    fun malformedNonBlankKemKeyFailsClosedToNullConfig() {
        val invalidInputs =
            listOf(
                // Odd length
                VALID_KEM_HEX_8F.dropLast(1),
                // Shorter than 1,216 bytes (64 hex chars / 32 bytes)
                VALID_PUBKEY,
                // One byte too short (1,215 bytes)
                VALID_KEM_HEX_8F.dropLast(2),
                // One byte too long (1,217 bytes)
                VALID_KEM_HEX_8F + "00",
                // Non-hex character at start, middle, and end
                "z" + VALID_KEM_HEX_8F.drop(1),
                VALID_KEM_HEX_8F.take(1_000) + "g" + VALID_KEM_HEX_8F.drop(1_001),
                VALID_KEM_HEX_8F.dropLast(1) + "q",
                // 0x prefix
                "0x" + VALID_KEM_HEX_8F.drop(2),
                // Internal whitespace
                VALID_KEM_HEX_8F.take(1_000) + " " + VALID_KEM_HEX_8F.drop(1_001),
                // Fullwidth Unicode digit (non-ASCII)
                "\uFF10" + VALID_KEM_HEX_8F.drop(1),
            )
        for (invalid in invalidInputs) {
            assertNull(
                "Malformed KEM key of length ${invalid.length} must fail closed",
                PushServerConfig.fromRaw(
                    rawPubkey = VALID_PUBKEY,
                    rawRelayHint = "wss://relay.example",
                    rawServerKemPublicKeyHex = invalid,
                ),
            )
        }
    }

    /** Verifies distinct KEM keys produce distinct config equality and SHA-256 digests. */
    @Test
    fun distinctKemKeysProduceDistinctConfigsAndDigests() {
        val configA = PushServerConfig.fromRaw(VALID_PUBKEY, null, VALID_KEM_HEX_8F)!!
        val configB = PushServerConfig.fromRaw(VALID_PUBKEY, null, "ab".repeat(1_216))!!
        val configNone = PushServerConfig.fromRaw(VALID_PUBKEY, null, null)!!

        assertNotEquals(configA, configB)
        assertNotEquals(configA, configNone)
        assertNotEquals(configA.serverKemPublicKeyDigestHex, configB.serverKemPublicKeyDigestHex)
        assertNull(configNone.serverKemPublicKeyDigestHex)
    }

    /** Ensures `toString()` reports only key presence and never exposes KEM key hex. */
    @Test
    fun toStringNeverExposesKemKeyHex() {
        val config = PushServerConfig.fromRaw(VALID_PUBKEY, "wss://relay.example", VALID_KEM_HEX_8F)!!
        val rendered = config.toString()

        assertTrue(rendered.contains("hasServerKemPublicKey=true"))
        assertFalse(rendered.contains(VALID_KEM_HEX_8F))
        assertFalse(rendered.contains("8f8f8f8f"))
    }

    /** Ensures direct constructor callers cannot supply malformed or non-canonical KEM hex. */
    @Test
    fun directConstructorRejectsNonCanonicalKemKeyHex() {
        assertThrows(IllegalArgumentException::class.java) {
            PushServerConfig(VALID_PUBKEY, null, "deadbeef")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PushServerConfig(VALID_PUBKEY, null, VALID_KEM_HEX_8F.uppercase())
        }
    }

    /** Verifies `app/build.gradle.kts` exposes the optional KEM key field across flavors and guards production. */
    @Test
    fun buildGradleWiresOptionalKemKeyFieldAcrossAllFlavorsAndGuardsProduction() {
        val source = buildGradleSource()
        val devBlock = source.substringAfter("create(\"dev\") {").substringBefore("create(\"preview\") {")
        val previewBlock = source.substringAfter("create(\"preview\") {").substringBefore("create(\"production\") {")
        val productionBlock = source.substringAfter("create(\"production\") {").substringBefore("create(\"staging\") {")
        val stagingBlock = source.substringAfter("create(\"staging\") {").substringBefore("listOf(\"dev\", \"preview\"")
        val guardBlock =
            source
                .substringAfter("val verifyProductionPushConfig =")
                .substringBefore("// Attach the guard to production packaging")

        assertTrue(devBlock.contains("WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX"))
        assertTrue(devBlock.contains("environmentRuntimeConfigProperty(\"dev\", \"PUSH_SERVER_KEM_PUBLIC_KEY_HEX\")"))
        assertTrue(
            previewBlock.contains(
                "buildConfigField(\"String\", \"WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX\", " +
                    "\"\".asBuildConfigString())",
            ),
        )
        assertTrue(productionBlock.contains("WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX"))
        assertTrue(productionBlock.contains("productionPushServerKemPublicKeyHex.asBuildConfigString()"))
        assertTrue(stagingBlock.contains("WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX"))
        assertTrue(
            stagingBlock.contains("environmentRuntimeConfigProperty(\"staging\", \"PUSH_SERVER_KEM_PUBLIC_KEY_HEX\")"),
        )
        assertTrue(guardBlock.contains("productionPushServerKemPublicKeyHex.isNotBlank()"))
        assertTrue(guardBlock.contains("mip05KemPublicKeyRegex.matches(productionPushServerKemPublicKeyHex.trim())"))
    }

    /** Reads `app/build.gradle.kts` from either the repository root or the `:app` test working directory. */
    private fun buildGradleSource(): String =
        sequenceOf(
            File("build.gradle.kts"),
            File("app/build.gradle.kts"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing app/build.gradle.kts")

    companion object {
        // 64 lowercase hex chars (32 bytes) — the legal shape for a Nostr secp256k1 pubkey.
        private const val VALID_PUBKEY = "73a4996bd18de19f6ac5f6ad42f5f2671eba6e5b739ea9695f07b00b0693fc04"

        // 2,432 lowercase hex chars (1,216 bytes) with every byte > 0x7f to guard signed-byte encoding.
        private val VALID_KEM_HEX_8F = "8f".repeat(PushServerConfig.SERVER_KEM_PUBLIC_KEY_BYTES)
        private const val EXPECTED_KEM_8F_SHA256_HEX =
            "03876572eacc710b41c179a7d8c038dcc3c5bad01baa198cab3bb95a5e21ec82"
    }
}
