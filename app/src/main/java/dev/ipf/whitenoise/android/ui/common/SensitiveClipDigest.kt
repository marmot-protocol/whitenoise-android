package dev.ipf.whitenoise.android.ui.common

import androidx.work.Data
import androidx.work.workDataOf
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val COPIED_MAC_KEY = "copied_hmac_sha256"
private const val COPIED_SALT_KEY = "copied_hmac_salt"

/** Unsalted digest input from older releases; read only so their pending clears still finish. */
private const val LEGACY_COPIED_DIGEST_KEY = "copied_sha256"
private const val SENSITIVE_CLIP_SALT_BYTES = 32
private const val SENSITIVE_CLIP_MAC = "HmacSHA256"
private const val SHA256_BYTES = 32

/** The pending clear's input: the clip identifier, a fresh random salt and the text's HMAC under that salt. */
internal fun sensitiveClipClearInput(
    text: String,
    clipId: String,
): Data {
    val salt = ByteArray(SENSITIVE_CLIP_SALT_BYTES).also(SecureRandom()::nextBytes)
    return workDataOf(
        COPIED_MAC_KEY to sensitiveClipMac(salt, text),
        COPIED_SALT_KEY to salt,
        COPIED_CLIP_ID_KEY to clipId,
    )
}

/**
 * Matches copied text against a pending clear's salted HMAC. Work an older release enqueued before an update carries
 * its unsalted SHA-256 instead, still compared so that secret is cleared; new work never stores one. A missing, empty
 * or wrong-length digest or salt gives no matcher, so [SensitiveClipboardClearWorker] clears the clipboard instead.
 */
internal fun Data.sensitiveCopyMatcher(): ((String) -> Boolean)? {
    val input = keyValueMap
    if (COPIED_MAC_KEY !in input && COPIED_SALT_KEY !in input) {
        val legacy = getByteArray(LEGACY_COPIED_DIGEST_KEY)?.takeIf { it.size == SHA256_BYTES }
        return legacy?.let { digest -> { text -> MessageDigest.isEqual(legacySensitiveClipDigest(text), digest) } }
    }
    val mac = getByteArray(COPIED_MAC_KEY)?.takeIf { it.size == SHA256_BYTES }
    val salt = getByteArray(COPIED_SALT_KEY)?.takeIf { it.size == SENSITIVE_CLIP_SALT_BYTES }
    return if (mac != null && salt != null) {
        { text -> MessageDigest.isEqual(sensitiveClipMac(salt, text), mac) }
    } else {
        null
    }
}

/** Authenticates the exact copied characters under a per-copy random [salt], for comparison without the secret. */
private fun sensitiveClipMac(
    salt: ByteArray,
    text: String,
): ByteArray {
    val mac = Mac.getInstance(SENSITIVE_CLIP_MAC)
    mac.init(SecretKeySpec(salt, SENSITIVE_CLIP_MAC))
    return mac.doFinal(text.toByteArray(Charsets.UTF_8))
}

/** The unsalted digest older releases stored; see [sensitiveCopyMatcher]. */
private fun legacySensitiveClipDigest(text: String): ByteArray {
    val bytes = text.toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes)
}
