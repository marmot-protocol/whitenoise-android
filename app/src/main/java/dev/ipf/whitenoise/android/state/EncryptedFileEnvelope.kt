package dev.ipf.whitenoise.android.state

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Versioned Keystore-backed AES-256-GCM file envelope (`WNE1` + version + 12-byte IV + ciphertext + 16-byte tag).
 * Used for private local files (contact pictures and finalized voice drafts) with domain- and path-bound AAD.
 */
internal object EncryptedFileEnvelope {
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val MAGIC = 0x574E4531 // "WNE1"
    private const val VERSION: Byte = 1
    private const val HEADER_BYTES = 5
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / Byte.SIZE_BITS
    const val OVERHEAD_BYTES: Int = HEADER_BYTES + IV_BYTES + TAG_BYTES

    /** True when [bytes] begins with the versioned `WNE1` envelope header. */
    fun hasEnvelopeHeader(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_BYTES) return false
        val header = ByteBuffer.wrap(bytes, 0, HEADER_BYTES)
        return header.int == MAGIC && header.get() == VERSION
    }

    /** True when [file] exists and begins with the versioned `WNE1` envelope header. */
    @Suppress("ReturnCount")
    fun isEncryptedFile(file: File): Boolean {
        if (!file.isFile || file.length() < OVERHEAD_BYTES + 1L) return false
        val prefix = ByteArray(HEADER_BYTES)
        return runCatching {
            FileInputStream(file).use { input ->
                var offset = 0
                while (offset < HEADER_BYTES) {
                    val read = input.read(prefix, offset, HEADER_BYTES - offset)
                    if (read < 0) return@use false
                    offset += read
                }
                hasEnvelopeHeader(prefix)
            }
        }.getOrDefault(false)
    }

    /** Encrypts [plaintext] into an authenticated `WNE1` envelope bound to [aad]. */
    fun encrypt(
        plaintext: ByteArray,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.secretKey())
        cipher.updateAAD(aad)
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            throw GeneralSecurityException("Unexpected AES-GCM IV size")
        }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteBuffer
            .allocate(HEADER_BYTES + IV_BYTES + ciphertext.size)
            .putInt(MAGIC)
            .put(VERSION)
            .put(iv)
            .put(ciphertext)
            .array()
    }

    /** Authenticates and decrypts an envelope bound to [aad]. */
    fun decrypt(
        encoded: ByteArray,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray {
        if (encoded.size <= OVERHEAD_BYTES) {
            throw GeneralSecurityException("Encrypted envelope is truncated")
        }
        val buffer = ByteBuffer.wrap(encoded)
        if (buffer.int != MAGIC || buffer.get() != VERSION) {
            throw GeneralSecurityException("Invalid encrypted envelope header")
        }
        val iv = ByteArray(IV_BYTES)
        buffer.get(iv)
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.secretKey(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(encoded, HEADER_BYTES + IV_BYTES, encoded.size - HEADER_BYTES - IV_BYTES)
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
    @Suppress("ReturnCount")
    fun readEncryptedFile(
        file: File,
        maxPlaintextBytes: Int,
        keyProvider: SecureStoreKeyProvider,
        aad: ByteArray,
    ): ByteArray? {
        val maxEncodedBytes = maxPlaintextBytes.toLong() + OVERHEAD_BYTES.toLong()
        if (!file.isFile || file.length() !in (OVERHEAD_BYTES + 1L)..maxEncodedBytes) return null
        return try {
            val encoded =
                file.inputStream().use {
                    dev.ipf.whitenoise.android.media.MediaPipeline
                        .readBoundedBytes(it, maxEncodedBytes.toInt())
                } ?: return null
            decrypt(encoded, keyProvider, aad)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}
