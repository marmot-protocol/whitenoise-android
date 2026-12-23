package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Keeps one wrapped software cache key in no-backup storage. All key and file work runs off main. */
internal class EnvelopeCacheKeyProvider(
    private val wrapped: AtomicFile,
    private val wrappingKey: DiskByteCacheKeyProvider,
    private val resetWrappingKey: () -> Unit,
    private val clearDerivatives: () -> Boolean,
    private val onCreated: () -> Unit = {},
    private val recoverOnlyFromAuthenticationFailure: Boolean = false,
) {
    private var cached: SecretKey? = null
    private val pendingResetMarker: File
        get() = File("${wrapped.baseFile.path}.reset-pending")

    /**
     * Returns the cached software key, unwrapping it from disk or creating/recovering it on first use. With
     * [recoverOnlyFromAuthenticationFailure], only a missing envelope creates a key and only a proven bad envelope
     * (failed authentication, wrong length or header) replaces it. Any other Keystore or I/O error is rethrown, so a
     * temporary fault never replaces the key and strands what it sealed.
     */
    @Synchronized
    fun getOrCreate(): SecretKey {
        cached?.let { return it }
        val key =
            try {
                unwrap()
            } catch (failure: GeneralSecurityException) {
                afterUnwrapFailure(failure)
            } catch (failure: IOException) {
                afterUnwrapFailure(failure)
            }
        cached = key
        return key
    }

    /** Retires the software key, cached derivatives and the isolated Android Keystore alias. */
    @Synchronized
    fun clear() {
        val backup = File("${wrapped.baseFile.path}.bak")
        val marker = pendingResetMarker
        val hadKey = cached != null || wrapped.baseFile.exists() || backup.exists() || marker.exists()
        cached = null
        wrapped.delete()
        val keyReset =
            if (hadKey) {
                runCatching {
                    resetWrappingKey()
                    if (marker.exists() && !marker.delete()) {
                        throw IOException("Could not clear display avatar key reset marker")
                    }
                }.onFailure { failure -> writePendingResetMarker(marker, failure) }
            } else {
                Result.success(Unit)
            }
        val diskClear =
            runCatching {
                if (!clearDerivatives()) throw IOException("Could not clear display avatar files")
            }
        keyReset
            .onFailure { keyFailure -> diskClear.exceptionOrNull()?.let(keyFailure::addSuppressed) }
            .getOrThrow()
        diskClear.getOrThrow()
    }

    /** Persists a marker next to the envelope so a retry still resets the Keystore wrapping alias. */
    private fun writePendingResetMarker(
        marker: File,
        cause: Throwable,
    ) {
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeBytes(ByteArray(0))
        }.onFailure(cause::addSuppressed)
    }

    /** Discards an unreadable or unauthentic envelope and creates a fresh key. */
    private fun recover(): SecretKey {
        clear()
        return create()
    }

    /** Creates a key for a missing envelope or recovers a bad one, or rethrows [failure] when it proves no loss. */
    private fun afterUnwrapFailure(failure: Exception): SecretKey {
        if (recoverOnlyFromAuthenticationFailure && !provesKeyLoss(failure)) throw failure
        return if (failure is FileNotFoundException) create() else recover()
    }

    /** Whether [failure] shows the key is gone: no envelope on disk, a malformed one, or one that fails to open. */
    private fun provesKeyLoss(failure: Exception): Boolean =
        when (failure) {
            is FileNotFoundException -> !envelopeExists()
            is InvalidEnvelopeException -> true
            is GeneralSecurityException -> failure.isAuthenticationFailure()
            else -> false
        }

    /** Whether the envelope or the backup [AtomicFile] restores it from is on disk. */
    private fun envelopeExists(): Boolean = wrapped.baseFile.exists() || File("${wrapped.baseFile.path}.bak").exists()

    /** Reads the exact-length key envelope, rejecting truncated or trailing bytes as an invalid envelope. */
    private fun readEnvelope(): ByteArray {
        val envelope = ByteArray(ENVELOPE_BYTES)
        DataInputStream(wrapped.openRead()).use { stream ->
            try {
                stream.readFully(envelope)
            } catch (truncated: EOFException) {
                throw InvalidEnvelopeException("Truncated display avatar key envelope", truncated)
            }
            if (stream.read() != -1) throw InvalidEnvelopeException("Invalid display avatar key envelope length")
        }
        return envelope
    }

    /** Validates the envelope header before using the wrapping key, then authenticates and decrypts the key. */
    private fun unwrap(): SecretKey {
        val envelope = readEnvelope()
        val header = ByteBuffer.wrap(envelope)
        val validHeader = header.int == MAGIC && header.short == VERSION && header.short.toInt() == AES_GCM_IV_BYTES
        if (!validHeader) throw InvalidEnvelopeException("Invalid display avatar key envelope")
        val iv = ByteArray(AES_GCM_IV_BYTES).also(header::get)
        val cipher = newAesGcmDecryptCipher(wrappingKey.getOrCreate(), iv, associatedData)
        val raw = cipher.doFinal(envelope, PREFIX_BYTES + AES_GCM_IV_BYTES, WRAPPED_BYTES)
        return try {
            if (raw.size != KEY_BYTES) throw InvalidEnvelopeException("Invalid display avatar key size")
            SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    /** Generates a new key, commits it with fsync and read-back verification, then notifies [onCreated]. */
    private fun create(): SecretKey {
        val raw = ByteArray(KEY_BYTES)
        SecureRandom().nextBytes(raw)
        try {
            val cipher = newAesGcmEncryptCipher(wrappingKey.getOrCreate(), associatedData)
            val envelope =
                ByteBuffer
                    .allocate(ENVELOPE_BYTES)
                    .putInt(MAGIC)
                    .putShort(VERSION)
                    .putShort(AES_GCM_IV_BYTES.toShort())
                    .put(cipher.iv)
                    .put(cipher.doFinal(raw))
                    .array()
            wrapped.writeAtomically(envelope, sync = true)
            if (!readEnvelope().contentEquals(envelope)) throw IOException("Could not commit display avatar key")
            runCatching(onCreated)
            return SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    private companion object {
        const val MAGIC = 0x574E4441
        const val VERSION: Short = 1
        const val PREFIX_BYTES = 8
        const val KEY_BYTES = 32
        const val WRAPPED_BYTES = KEY_BYTES + AES_GCM_TAG_BYTES
        const val ENVELOPE_BYTES = PREFIX_BYTES + AES_GCM_IV_BYTES + WRAPPED_BYTES
        val associatedData = "whitenoise.display_avatars.dek.v1".encodeToByteArray() + byteArrayOf(0, VERSION.toByte())
    }
}

/** Binds a chunk's index and plaintext length to [payloadAad] so chunks cannot be reordered or truncated. */
internal fun buildCacheChunkAad(
    payloadAad: ByteArray,
    chunkIndex: Int,
    plaintextBytes: Int,
): ByteArray =
    payloadAad +
        ByteBuffer
            .allocate(Int.SIZE_BYTES * 2)
            .putInt(chunkIndex)
            .putInt(plaintextBytes)
            .array()

/** A key envelope proven unusable by its own bytes: truncated, over-long, or with a bad header or key size. */
private class InvalidEnvelopeException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
