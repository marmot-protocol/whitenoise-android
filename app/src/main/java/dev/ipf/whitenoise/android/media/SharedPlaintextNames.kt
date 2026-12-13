package dev.ipf.whitenoise.android.media

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val ACCOUNT_SHARE_PREFIX = "account_"
internal const val APP_INVITE_CARD_PREFIX = "app_invite_card_"

/** Legacy FileProvider copies did not identify their owner; generic app-invite cards carry no account data. */
internal fun isUnownedPrivateShare(name: String): Boolean {
    val accountScoped = name.startsWith(ACCOUNT_SHARE_PREFIX)
    val genericInviteCard = name.startsWith(APP_INVITE_CARD_PREFIX)
    return !accountScoped && !genericInviteCard
}

private const val SHARE_KEY_NAME = "shared_plaintext_filename_key"
private const val SHARE_KEY_BYTES = 32
private const val IDENTIFIER_TAG_BYTES = 16
private const val UNSIGNED_BYTE_MASK = 0xff
private const val SHARE_MAC = "HmacSHA256"
private val keyLock = Any()

/** Returns a stable account prefix that a recipient cannot derive from the public key. Call from disk IO. */
internal fun sharedPlaintextPrefix(
    context: Context,
    accountRef: String,
): String {
    require(accountRef.isNotBlank())
    val key = sharedPlaintextKey(context.noBackupFilesDir)
    val mac = Mac.getInstance(SHARE_MAC).apply { init(SecretKeySpec(key, SHARE_MAC)) }
    return formatSharePrefix(mac.doFinal(accountRef.encodeToByteArray()))
}

/**
 * Computes a domain-separated, install-local HMAC tag for a tracked shared-media identifier, or null when
 * [createKeyIfMissing] is false and no install key exists yet. Call from disk IO.
 */
internal fun sharedPlaintextIdentifierTag(
    context: Context,
    domain: String,
    value: String,
    createKeyIfMissing: Boolean = true,
): String? {
    val normalized = value.trim().lowercase(Locale.ROOT)
    val key =
        when {
            normalized.isEmpty() -> null
            createKeyIfMissing -> sharedPlaintextKey(context.noBackupFilesDir)
            else -> existingSharedPlaintextKeyOrNull(context.noBackupFilesDir)
        }
    return key?.let { bytes ->
        val mac = Mac.getInstance(SHARE_MAC).apply { init(SecretKeySpec(bytes, SHARE_MAC)) }
        val digest = mac.doFinal("$domain\u0000$normalized".encodeToByteArray())
        digest.take(IDENTIFIER_TAG_BYTES).joinToString("") { "%02x".format(it.toInt() and UNSIGNED_BYTE_MASK) }
    }
}

/** Identifies older staged names for cleanup and new transcript staging outside the FileProvider roots. */
internal fun legacySharedPlaintextPrefix(accountRef: String): String =
    formatSharePrefix(MessageDigest.getInstance("SHA-256").digest(accountRef.encodeToByteArray()))

private fun formatSharePrefix(bytes: ByteArray): String {
    val owner = bytes.joinToString("") { "%02x".format(it.toInt() and UNSIGNED_BYTE_MASK) }
    return "$ACCOUNT_SHARE_PREFIX${owner}_"
}

/** Reads the installation key when already persisted without creating one on a pure purge path. */
private fun existingSharedPlaintextKeyOrNull(directory: File): ByteArray? =
    synchronized(keyLock) {
        val keyFile = AtomicFile(File(directory, SHARE_KEY_NAME))
        val key =
            try {
                keyFile.readFully()
            } catch (_: FileNotFoundException) {
                return@synchronized null
            }
        key.takeIf { it.size == SHARE_KEY_BYTES }
    }

/** Atomically creates the installation key and verifies it is readable before staging any files. */
private fun sharedPlaintextKey(directory: File): ByteArray =
    synchronized(keyLock) {
        val keyFile = AtomicFile(File(directory, SHARE_KEY_NAME))
        val key =
            try {
                keyFile.readFully()
            } catch (_: FileNotFoundException) {
                val generated = ByteArray(SHARE_KEY_BYTES).also(SecureRandom()::nextBytes)
                val output = keyFile.startWrite()
                try {
                    output.write(generated)
                    keyFile.finishWrite(output)
                } catch (error: IOException) {
                    keyFile.failWrite(output)
                    throw error
                }
                val persisted = keyFile.readFully()
                check(persisted.contentEquals(generated)) { "could not persist share filename key" }
                persisted
            }
        check(key.size == SHARE_KEY_BYTES) { "invalid share filename key" }
        key
    }
