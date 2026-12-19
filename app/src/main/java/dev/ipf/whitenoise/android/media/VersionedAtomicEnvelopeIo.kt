package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import java.io.DataInputStream
import javax.crypto.SecretKey

/** Reads raw bytes from [file] and verifies the [spec] header without looking up or creating a key. */
internal fun readVersionedAtomicEnvelopeBytes(
    file: AtomicFile,
    spec: VersionedEnvelopeSpec,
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
    }
}

/** Authenticates header-checked [stored] bytes using [keyProvider] and touches [file] if stale. */
internal fun decryptVersionedAtomicEnvelopeBytes(
    stored: ByteArray,
    file: AtomicFile,
    spec: VersionedEnvelopeSpec,
    keyProvider: () -> SecretKey,
): ByteArray? =
    runCatchingEnvelopeFaults {
        decryptVersionedEnvelope(stored, spec, keyProvider()).also { touchFileIfStale(file.baseFile) }
    }
