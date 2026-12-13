package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val AES_GCM_ALGORITHM = "AES/GCM/NoPadding"
internal const val AES_GCM_IV_BYTES = 12
internal const val AES_GCM_TAG_BYTES = 16
internal const val AES_GCM_TAG_BITS = AES_GCM_TAG_BYTES * Byte.SIZE_BITS

/** Minimum age before a cache file's modification time is refreshed to approximate LRU order. */
internal const val CACHE_TOUCH_INTERVAL_MS = 60L * 60L * 1000L

/** Bytes of magic plus version preceding the IV in a versioned envelope. */
internal const val VERSIONED_ENVELOPE_HEADER_BYTES = 5

/** Fixed envelope bytes added to the plaintext: header, IV and authentication tag. */
internal const val VERSIONED_ENVELOPE_OVERHEAD = VERSIONED_ENVELOPE_HEADER_BYTES + AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES

/** Identifies a versioned single-payload `[4B magic][1B version][12B iv][ciphertext+16B tag]` file envelope. */
internal class VersionedEnvelopeSpec(
    val magic: Int,
    val version: Byte,
    val aad: ByteArray,
    val maxPayload: Int = 0,
)

/** Throws [IOException] with [message] when [condition] is false. */
@Throws(IOException::class)
internal fun requireCacheEnvelope(
    condition: Boolean,
    message: String,
) {
    if (!condition) throw IOException(message)
}

/** Initializes an AES-GCM encryption cipher bound to [aad], rejecting unexpected IV lengths. */
@Throws(GeneralSecurityException::class)
internal fun newAesGcmEncryptCipher(
    key: SecretKey,
    aad: ByteArray,
): Cipher =
    Cipher.getInstance(AES_GCM_ALGORITHM).also { cipher ->
        cipher.init(Cipher.ENCRYPT_MODE, key)
        if (cipher.iv == null || cipher.iv.size != AES_GCM_IV_BYTES) {
            throw GeneralSecurityException("AES-GCM provider returned an invalid IV size")
        }
        cipher.updateAAD(aad)
    }

/** Initializes an AES-GCM decryption cipher bound to [iv] and [aad]. */
@Throws(GeneralSecurityException::class)
internal fun newAesGcmDecryptCipher(
    key: SecretKey,
    iv: ByteArray,
    aad: ByteArray,
): Cipher =
    Cipher.getInstance(AES_GCM_ALGORITHM).also { cipher ->
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(AES_GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
    }

/** True when [bytes] starts with the 4-byte [magic] and 1-byte [version] header. */
internal fun hasVersionedEnvelopeHeader(
    bytes: ByteArray,
    magic: Int,
    version: Byte,
): Boolean {
    if (bytes.size < VERSIONED_ENVELOPE_HEADER_BYTES) return false
    val header = ByteBuffer.wrap(bytes, 0, VERSIONED_ENVELOPE_HEADER_BYTES)
    return header.int == magic && header.get() == version
}

/** Encrypts [plaintext] into `[4B magic][1B version][12B iv][ciphertext+16B tag]` bound to [spec]. */
@Throws(GeneralSecurityException::class)
internal fun encryptVersionedEnvelope(
    plaintext: ByteArray,
    spec: VersionedEnvelopeSpec,
    key: SecretKey,
): ByteArray {
    val cipher = newAesGcmEncryptCipher(key, spec.aad)
    val ciphertext = cipher.doFinal(plaintext)
    return ByteBuffer
        .allocate(VERSIONED_ENVELOPE_HEADER_BYTES + AES_GCM_IV_BYTES + ciphertext.size)
        .putInt(spec.magic)
        .put(spec.version)
        .put(cipher.iv)
        .put(ciphertext)
        .array()
}

/** Authenticates and decrypts `[4B magic][1B version][12B iv][ciphertext+16B tag]` bound to [spec]. */
@Throws(GeneralSecurityException::class)
internal fun decryptVersionedEnvelope(
    encoded: ByteArray,
    spec: VersionedEnvelopeSpec,
    key: SecretKey,
): ByteArray {
    if (encoded.size <= VERSIONED_ENVELOPE_OVERHEAD) throw GeneralSecurityException("Encrypted envelope is truncated")
    val header = ByteBuffer.wrap(encoded)
    if (header.int != spec.magic || header.get() != spec.version) {
        throw GeneralSecurityException("Invalid encrypted envelope header")
    }
    val iv = ByteArray(AES_GCM_IV_BYTES).also(header::get)
    val cipher = newAesGcmDecryptCipher(key, iv, spec.aad)
    return cipher.doFinal(encoded, header.position(), header.remaining())
}

/**
 * Writes [bytes] atomically, optionally calling `fd.sync()` before finishing the atomic rename. [verify] runs after
 * the rename and still inside the failure path, so a failed readback also removes the staged `.new` file.
 */
@Suppress("TooGenericExceptionCaught") // Preserve AtomicFile's previous version on every write failure.
@Throws(IOException::class)
internal fun AtomicFile.writeAtomically(
    bytes: ByteArray,
    sync: Boolean = false,
    verify: () -> Unit = {},
) {
    val out = startWrite()
    try {
        out.write(bytes)
        if (sync) out.fd.sync()
        finishWrite(out)
        verify()
    } catch (failure: Throwable) {
        failWrite(out)
        throw failure
    }
}

/** Updates [file]'s modification time when at least [CACHE_TOUCH_INTERVAL_MS] has elapsed since [lastTouchedMs]. */
internal fun touchFileIfStale(
    file: File,
    lastTouchedMs: Long = file.lastModified(),
    onTouched: (Long) -> Unit = {},
) {
    val now = System.currentTimeMillis()
    if (now - lastTouchedMs < CACHE_TOUCH_INTERVAL_MS) return
    onTouched(now)
    file.setLastModified(now)
}

/** Reads and authenticates a versioned atomic file envelope, returning null on miss or corruption. */
internal fun openVersionedAtomicEnvelope(
    file: AtomicFile,
    spec: VersionedEnvelopeSpec,
    keyProvider: () -> SecretKey,
): ByteArray? {
    val size = file.baseFile.length()
    val range = (VERSIONED_ENVELOPE_OVERHEAD + 1).toLong()..(VERSIONED_ENVELOPE_OVERHEAD + spec.maxPayload).toLong()
    if (size !in range) return null
    return runCatchingEnvelopeFaults {
        ByteArray(size.toInt())
            .takeIf { buf ->
                DataInputStream(file.openRead()).use { input ->
                    input.readFully(buf)
                    input.read() == -1
                }
            }?.takeIf { stored -> hasVersionedEnvelopeHeader(stored, spec.magic, spec.version) }
            // The header check precedes the key lookup, so foreign or old-format files never reach decryption.
            ?.let { stored ->
                decryptVersionedEnvelope(stored, spec, keyProvider()).also { touchFileIfStale(file.baseFile) }
            }
    }
}

/** Encrypts and atomically stores [payload] under [spec], returning written byte count or null on fault. */
internal fun sealVersionedAtomicEnvelope(
    file: AtomicFile,
    spec: VersionedEnvelopeSpec,
    payload: ByteArray,
    keyProvider: () -> SecretKey,
): Int? {
    if (payload.isEmpty() || (spec.maxPayload > 0 && payload.size > spec.maxPayload)) return null
    return runCatchingEnvelopeFaults {
        val encoded = encryptVersionedEnvelope(payload, spec, keyProvider())
        file.writeAtomically(encoded)
        encoded.size
    }
}

/**
 * Runs [block], mapping crypto-provider and I/O faults to null: corrupt envelopes and a temporarily unavailable
 * keystore read as a cache miss, and a failed cache write leaves the ordinary local source unchanged.
 */
internal inline fun <T> runCatchingEnvelopeFaults(block: () -> T?): T? =
    try {
        block()
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IOException) {
        null
    }
