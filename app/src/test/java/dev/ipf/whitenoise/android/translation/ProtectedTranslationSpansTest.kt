package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.core.NostrBech32Codec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProtectedTranslationSpansTest {
    private val npub = "npub1" + "q".repeat(58)
    private val validChecksumNsec = encodeBech32("nsec", ByteArray(32) { index -> (index + 1).toByte() })
    private val validChecksumNcryptsec =
        encodeBech32("ncryptsec", ByteArray(91) { index -> ((index + 7) and 0xff).toByte() })
    private val shapeOnlyNsec = "nsec1" + "q".repeat(58)
    private val shapeOnlyNcryptsec = "ncryptsec1" + "q".repeat(152)

    private fun run(
        text: String,
        engine: (String) -> String,
    ) = runBlocking { translateKeepingProtectedSpans(text) { engine(it) } }

    @Test
    fun mentionSurvivesAnEngineThatReordersAroundIt() {
        val out =
            run("Hello @$npub, how are you?") {
                "Bonjour ${it.substringAfter("Hello ").substringBefore(",")}, ça va ?"
            }
        assertEquals("Bonjour @$npub, ça va ?", out)
    }

    @Test
    fun mangledPlaceholderFallsBackToPieceByPiece() {
        val calls = mutableListOf<String>()
        val out =
            run("Hi nostr:$npub bye") {
                calls += it
                if (it.contains("ZQ")) "Hola" else it.uppercase()
            }
        assertEquals("HI nostr:$npub BYE", out)
        assertEquals(listOf("Hi ZQ0Z bye", "Hi", "bye"), calls)
    }

    @Test
    fun urlsCodeAndShortcodesAreKept() {
        val text = "see https://example.com/a?b=1 and `code` :party_blob:"
        assertEquals(text, run(text) { it })
    }

    @Test
    fun onlyAMentionNeedsNoEngine() {
        assertEquals("@$npub", run("@$npub") { error("engine called") })
    }

    @Test
    fun plainTextIsPassedThrough() {
        assertEquals("X", run("plain") { "X" })
    }

    @Test
    fun nsecAndNcryptsecSecretsNeverReachEngineInDirectOrFallbackPaths() {
        val standaloneSecrets =
            listOf(
                validChecksumNsec,
                "nostr:$validChecksumNsec",
                "NOSTR:${validChecksumNsec.uppercase()}",
                validChecksumNcryptsec,
                "nostr:$validChecksumNcryptsec",
                shapeOnlyNsec,
                shapeOnlyNcryptsec,
            )
        for (secret in standaloneSecrets) {
            assertEquals(secret, run(secret) { error("secret reached engine: $it") })
        }

        val embeddedCases =
            listOf(
                "Keep $validChecksumNsec safe" to validChecksumNsec,
                "Keep nostr:$validChecksumNsec safe" to validChecksumNsec,
                "Keep key${validChecksumNsec}thanks" to validChecksumNsec,
                "Backup $validChecksumNcryptsec now" to validChecksumNcryptsec,
                "Backup $shapeOnlyNsec and $shapeOnlyNcryptsec" to shapeOnlyNsec,
                "See https://example.com/import?k=$validChecksumNsec please" to validChecksumNsec,
                "Code `$validChecksumNsec` here" to validChecksumNsec,
            )
        for ((input, secret) in embeddedCases) {
            val directSeen = mutableListOf<String>()
            val directOut =
                run(input) { payload ->
                    directSeen += payload
                    payload
                }
            assertEquals(input, directOut)
            assertFalse(
                "direct path leaked secret for $input",
                directSeen.any { it.contains(secret, ignoreCase = true) },
            )

            val fallbackSeen = mutableListOf<String>()
            val fallbackOut =
                run(input) { payload ->
                    fallbackSeen += payload
                    if (payload.contains("ZQ")) "mangled" else payload
                }
            assertEquals(input, fallbackOut)
            assertFalse(
                "fallback path leaked secret for $input",
                fallbackSeen.any { it.contains(secret, ignoreCase = true) },
            )
        }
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
        val expanded = hrp.map { it.code shr 5 } + listOf(0) + hrp.map { it.code and 31 }
        val polymod = polymod(expanded + data + List(6) { 0 }) xor 1
        val checksum = (0 until 6).map { index -> (polymod ushr (5 * (5 - index))) and 31 }
        val encoded = (data + checksum).joinToString("") { BECH32_CHARSET[it].toString() }
        return "${hrp}1$encoded"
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
