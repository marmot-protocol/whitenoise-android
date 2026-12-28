package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.BuildConfig
import java.security.MessageDigest
import java.util.Locale

/**
 * Build-time configuration for the MIP-05 push gateway. The pubkey identifies
 * the push server that wraps the FCM payload as a gift-wrapped Nostr event;
 * the optional server KEM public key enables `marmot-push-v2` post-quantum
 * token encryption; the relay hint tells the server which relay to publish
 * that event to so Marmot can pick it up on the receiver side.
 *
 * Values are sourced from `local.properties` (or the build environment) via
 * [BuildConfig.WHITENOISE_PUSH_SERVER_PUBKEY_HEX],
 * [BuildConfig.WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX], and
 * [BuildConfig.WHITENOISE_PUSH_RELAY_HINT]. When the pubkey is unset — or a
 * non-blank KEM key is malformed — the config is `null` and the runtime skips
 * push registration rather than silently downgrading encryption.
 */
data class PushServerConfig(
    val serverPubkeyHex: String,
    val relayHint: String?,
    private val serverKemPublicKeyHex: String? = null,
) {
    init {
        require(serverKemPublicKeyHex == null || isValidKemHex(serverKemPublicKeyHex)) {
            "serverKemPublicKeyHex must be null or $SERVER_KEM_PUBLIC_KEY_HEX_LENGTH lowercase hex chars"
        }
    }

    /** Lowercase SHA-256 hex digest of the decoded server KEM public key, or `null` when unset. */
    val serverKemPublicKeyDigestHex: String? by lazy {
        serverKemPublicKeyHex?.let { sha256Hex(decodeHexBytes(it)) }
    }

    /** Returns a fresh copy of the 1,216-byte `marmot-push-v2` X-Wing server KEM public key, or `null`. */
    fun serverKemPublicKeyBytes(): ByteArray? = serverKemPublicKeyHex?.let(::decodeHexBytes)

    /** Formats this config for diagnostics without exposing the raw server KEM public key. */
    override fun toString(): String =
        "PushServerConfig(serverPubkeyHex=$serverPubkeyHex, relayHint=$relayHint, " +
            "hasServerKemPublicKey=${serverKemPublicKeyHex != null})"

    companion object {
        internal const val SERVER_PUBKEY_HEX_LENGTH = 64
        internal const val SERVER_KEM_PUBLIC_KEY_BYTES = 1_216
        internal const val SERVER_KEM_PUBLIC_KEY_HEX_LENGTH = SERVER_KEM_PUBLIC_KEY_BYTES * 2

        /**
         * The current build's push config, or `null` if push is unconfigured
         * (no `WHITENOISE_PUSH_SERVER_PUBKEY_HEX` set) or if a non-blank
         * `WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX` is malformed.
         */
        fun current(): PushServerConfig? =
            fromRaw(
                rawPubkey = BuildConfig.WHITENOISE_PUSH_SERVER_PUBKEY_HEX,
                rawRelayHint = BuildConfig.WHITENOISE_PUSH_RELAY_HINT,
                rawServerKemPublicKeyHex = BuildConfig.WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX,
            )

        /** Parses raw build-config strings into a validated config, failing closed to `null` on invalid values. */
        @Suppress("ReturnCount")
        internal fun fromRaw(
            rawPubkey: String?,
            rawRelayHint: String?,
            rawServerKemPublicKeyHex: String? = null,
        ): PushServerConfig? {
            val pubkey = rawPubkey?.trim()?.lowercase(Locale.ROOT).orEmpty()
            // A Nostr/MIP-05 server pubkey is a 32-byte secp256k1 key. Anything
            // other than exactly 64 hex chars is a misconfiguration we'd rather
            // refuse to register against than silently fail deep in the FFI.
            if (pubkey.length != SERVER_PUBKEY_HEX_LENGTH || !isHex(pubkey)) return null
            val relayHint = rawRelayHint?.trim()?.takeIf { it.isNotEmpty() }
            val kemPublicKeyHex =
                rawServerKemPublicKeyHex?.trim()?.takeIf { it.isNotEmpty() }?.let { nonBlank ->
                    val normalized = nonBlank.lowercase(Locale.ROOT)
                    if (!isValidKemHex(normalized)) return null
                    normalized
                }
            return PushServerConfig(
                serverPubkeyHex = pubkey,
                relayHint = relayHint,
                serverKemPublicKeyHex = kemPublicKeyHex,
            )
        }

        /** Returns whether [v] is an exact 2,432-character lowercase ASCII hex KEM public key. */
        private fun isValidKemHex(v: String): Boolean = v.length == SERVER_KEM_PUBLIC_KEY_HEX_LENGTH && isHex(v)

        /** Returns whether every character in [value] is lowercase ASCII hexadecimal. */
        private fun isHex(value: String): Boolean = value.all { it in HEX_CHARS }

        /** Decodes a validated even-length lowercase ASCII hex string into raw bytes. */
        private fun decodeHexBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (index in out.indices) {
                val high = hexNibble(hex[index * 2])
                val low = hexNibble(hex[index * 2 + 1])
                out[index] = ((high shl HEX_NIBBLE_BITS) or low).toByte()
            }
            return out
        }

        /** Converts one lowercase ASCII hex digit [ch] to its 4-bit integer value. */
        private fun hexNibble(ch: Char): Int =
            when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + HEX_ALPHA_OFFSET
                else -> throw IllegalArgumentException("Invalid lowercase hex character")
            }

        /** Computes the lowercase hex SHA-256 digest of [bytes]. */
        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            for (index in digest.indices) {
                val unsigned = digest[index].toInt() and UNSIGNED_BYTE_MASK
                chars[index * 2] = HEX_ALPHABET[unsigned ushr HEX_NIBBLE_BITS]
                chars[index * 2 + 1] = HEX_ALPHABET[unsigned and LOW_NIBBLE_MASK]
            }
            return String(chars)
        }

        private val HEX_CHARS = ('0'..'9').toSet() + ('a'..'f').toSet()
        private const val HEX_ALPHABET = "0123456789abcdef"
        private const val HEX_NIBBLE_BITS = 4
        private const val HEX_ALPHA_OFFSET = 10
        private const val UNSIGNED_BYTE_MASK = 0xff
        private const val LOW_NIBBLE_MASK = 0x0f
    }
}
