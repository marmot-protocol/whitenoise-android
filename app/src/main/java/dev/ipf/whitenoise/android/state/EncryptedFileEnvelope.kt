package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.VERSIONED_ENVELOPE_HEADER_BYTES
import dev.ipf.whitenoise.android.media.VERSIONED_ENVELOPE_OVERHEAD
import dev.ipf.whitenoise.android.media.VersionedEnvelopeSpec
import dev.ipf.whitenoise.android.media.decryptVersionedEnvelope
import dev.ipf.whitenoise.android.media.encryptVersionedEnvelope
import dev.ipf.whitenoise.android.media.hasVersionedEnvelopeHeader
import dev.ipf.whitenoise.android.media.readExactly
import dev.ipf.whitenoise.android.media.runCatchingEnvelopeFaults
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.GeneralSecurityException

/**
 * Versioned Keystore-backed AES-256-GCM file envelope (`WNE1` + version + 12-byte IV + ciphertext + 16-byte tag).
 * Used for private local files (contact pictures and finalized voice drafts) with domain- and path-bound AAD.
 */
internal object EncryptedFileEnvelope {
    private const val MAGIC = 0x574E4531 // "WNE1"
    private const val VERSION: Byte = 1

    /** Fixed bytes added to plaintext: header, IV and authentication tag. */
    const val OVERHEAD_BYTES: Int = VERSIONED_ENVELOPE_OVERHEAD

    /** True when [bytes] begins with the versioned `WNE1` envelope header. */
    fun hasEnvelopeHeader(bytes: ByteArray): Boolean = hasVersionedEnvelopeHeader(bytes, MAGIC, VERSION)

    /** True when [file] exists and begins with the versioned `WNE1` envelope header. */
    fun isEncryptedFile(file: File): Boolean {
        if (!file.isFile || file.length() < OVERHEAD_BYTES + 1L) return false
        return runCatching {
            FileInputStream(file).use { hasEnvelopeHeader(it.readExactly(VERSIONED_ENVELOPE_HEADER_BYTES)) }
        }.getOrDefault(false)
    }

    /** Encrypts [plaintext] into an authenticated `WNE1` envelope bound to [aad]. */
    fun encrypt(
        plaintext: ByteArray,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray {
        val spec = VersionedEnvelopeSpec(MAGIC, VERSION, aad)
        return encryptVersionedEnvelope(plaintext, spec, keyProvider.secretKey())
    }

    /** Authenticates and decrypts an envelope bound to [aad]. */
    fun decrypt(
        encoded: ByteArray,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray {
        if (encoded.size <= OVERHEAD_BYTES) throw GeneralSecurityException("Encrypted envelope is truncated")
        if (!hasEnvelopeHeader(encoded)) throw GeneralSecurityException("Invalid encrypted envelope header")
        val spec = VersionedEnvelopeSpec(MAGIC, VERSION, aad)
        return decryptVersionedEnvelope(encoded, spec, keyProvider.secretKey())
    }

    /** Encrypts [plaintext] and durably syncs the ciphertext envelope to [file]. */
    fun writeEncryptedFile(
        file: File,
        plaintext: ByteArray,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ) {
        val encoded = encrypt(plaintext, keyProvider, aad)
        FileOutputStream(file).use { output ->
            output.write(encoded)
            output.fd.sync()
        }
    }

    /** Reads, authenticates, and decrypts a bounded file; returns null on missing, tampered, or unavailable key. */
    fun readEncryptedFile(
        file: File,
        maxPlaintextBytes: Int,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray? {
        val maxEncodedBytes = maxPlaintextBytes.toLong() + OVERHEAD_BYTES.toLong()
        if (!file.isFile || file.length() !in (OVERHEAD_BYTES + 1L)..maxEncodedBytes) return null
        return runCatchingEnvelopeFaults {
            val encoded = file.inputStream().use { MediaPipeline.readBoundedBytes(it, maxEncodedBytes.toInt()) }
            encoded?.let { decrypt(it, keyProvider, aad) }
        }
    }
}
