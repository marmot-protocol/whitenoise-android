package dev.ipf.whitenoise.android.amber

import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostr.NostrEventVerifier
import dev.ipf.whitenoise.android.core.nostr.toHex
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

internal const val AMBER_RECONNECT_CHALLENGE_KIND = 450
private const val AMBER_RECONNECT_CHALLENGE_TAG = "challenge"
private const val AMBER_RECONNECT_CHALLENGE_NONCE_BYTES = 32
private const val AMBER_RECONNECT_CHALLENGE_CONTENT = "White Noise signer reconnect proof"
private const val MILLIS_PER_SECOND = 1000L

/**
 * Fresh unsigned NIP-01 challenge event used to prove private-key possession over a fresh nonce
 * before persisting an unpinned Amber signer package and certificate pin during setup reconnect (#5126).
 */
internal data class AmberReconnectChallenge(
    val pubkeyHex: String,
    val createdAt: Long,
    val nonceHex: String,
) {
    val normalizedPubkeyHex: String = pubkeyHex.lowercase(Locale.ROOT)
    val expectedTags: List<List<String>> = listOf(listOf(AMBER_RECONNECT_CHALLENGE_TAG, nonceHex))

    fun toUnsignedEventJson(): String =
        JSONObject()
            .put("pubkey", normalizedPubkeyHex)
            .put("created_at", createdAt)
            .put("kind", AMBER_RECONNECT_CHALLENGE_KIND)
            .put("tags", JSONArray().put(JSONArray().put(AMBER_RECONNECT_CHALLENGE_TAG).put(nonceHex)))
            .put("content", AMBER_RECONNECT_CHALLENGE_CONTENT)
            .toString()

    /**
     * Parses [signedEventJson], ensures the signed event matches every challenge field (pubkey, kind,
     * created_at, content, and fresh nonce tag), and verifies its canonical event ID and signature.
     */
    fun verifySignedEvent(
        signedEventJson: String,
        verifySignature: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
    ): Boolean {
        val parsed = runCatching { NostrEvent.fromJson(JSONObject(signedEventJson)) }.getOrNull() ?: return false
        val matchesChallenge =
            parsed.pubkey == normalizedPubkeyHex &&
                parsed.kind == AMBER_RECONNECT_CHALLENGE_KIND &&
                parsed.createdAt == createdAt &&
                parsed.content == AMBER_RECONNECT_CHALLENGE_CONTENT &&
                parsed.tags == expectedTags
        return matchesChallenge && verifySignature(parsed)
    }

    companion object {
        private val secureRandom = SecureRandom()

        fun create(
            pubkeyHex: String,
            nowSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND,
        ): AmberReconnectChallenge {
            val nonce = ByteArray(AMBER_RECONNECT_CHALLENGE_NONCE_BYTES).also(secureRandom::nextBytes).toHex()
            return AmberReconnectChallenge(
                pubkeyHex = pubkeyHex.lowercase(Locale.ROOT),
                createdAt = nowSeconds,
                nonceHex = nonce,
            )
        }
    }
}
