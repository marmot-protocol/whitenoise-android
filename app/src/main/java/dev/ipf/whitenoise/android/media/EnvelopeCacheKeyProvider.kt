package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import java.io.DataInputStream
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
) {
    private var cached: SecretKey? = null
    private val pendingResetMarker: File
        get() = File("${wrapped.baseFile.path}.reset-pending")

    @Synchronized
    fun getOrCreate(): SecretKey {
        cached?.let { return it }
        val key =
            try {
                unwrap()
            } catch (_: FileNotFoundException) {
                create()
            } catch (_: GeneralSecurityException) {
                recover()
            } catch (_: IOException) {
                recover()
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

    private fun writePendingResetMarker(
        marker: File,
        cause: Throwable,
    ) {
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeBytes(ByteArray(0))
        }.onFailure(cause::addSuppressed)
    }

    private fun recover(): SecretKey {
        clear()
        return create()
    }

    private fun readEnvelope(): ByteArray {
        val envelope = ByteArray(ENVELOPE_BYTES)
        DataInputStream(wrapped.openRead()).use { stream ->
            stream.readFully(envelope)
            if (stream.read() != -1) throw IOException("Invalid display avatar key envelope length")
        }
        return envelope
    }

    private fun unwrap(): SecretKey {
        val envelope = readEnvelope()
        val header = ByteBuffer.wrap(envelope)
        val validHeader = header.int == MAGIC && header.short == VERSION && header.short.toInt() == AES_GCM_IV_BYTES
        if (!validHeader) throw IOException("Invalid display avatar key envelope")
        val iv = ByteArray(AES_GCM_IV_BYTES).also(header::get)
        val cipher = newAesGcmDecryptCipher(wrappingKey.getOrCreate(), iv, associatedData)
        val raw = cipher.doFinal(envelope, PREFIX_BYTES + AES_GCM_IV_BYTES, WRAPPED_BYTES)
        return try {
            if (raw.size != KEY_BYTES) throw IOException("Invalid display avatar key size")
            SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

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
