package dev.ipf.whitenoise.android.audio

import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.AndroidKeystoreSecretKeyProvider
import dev.ipf.whitenoise.android.state.EncryptedFileEnvelope
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral decrypted file handle for sandboxed playback or waveform decoding of an encrypted voice draft.
 * Closing deletes the temporary file immediately and releases any plaintext-cache hold; non-draft files are
 * borrowed read-only and never deleted.
 */
internal class EphemeralVoiceDraftFile(
    val file: File,
    private val deleteOnClose: Boolean,
    private val heldInCache: Boolean = false,
) {
    private val closed = AtomicBoolean(false)

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (deleteOnClose) runCatching { file.delete() }
        if (heldInCache) AttachmentPlaintextCache.unprotectPublicationFile(file)
    }

    inline fun <R> use(block: (EphemeralVoiceDraftFile) -> R): R =
        try {
            block(this)
        } finally {
            close()
        }
}

/**
 * Keystore-backed AES-256-GCM encryption for finalized voice drafts stored under `noBackupFilesDir/voice-drafts/`.
 * Associated data binds each ciphertext to its hashed account directory, hashed chat directory, and take filename.
 */
internal object VoiceDraftCipher {
    const val ENCRYPTED_EXTENSION = "enc"
    const val EPHEMERAL_PLAYBACK_PREFIX = "draft-playback-"
    private const val KEY_ALIAS = "whitenoise.voice_drafts.aes_gcm.v1"
    private const val MAX_DRAFT_BYTES = 32 * 1024 * 1024

    @Volatile
    private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

    /** Robolectric cannot load Android Keystore; production always uses its Keystore-backed key. */
    @VisibleForTesting
    internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
        keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
    }

    /** True when [file] is stored as an encrypted voice draft envelope rather than plaintext M4A. */
    fun isEncryptedDraft(file: File): Boolean {
        if (file.name.endsWith(".$ENCRYPTED_EXTENSION")) return true
        return EncryptedFileEnvelope.isEncryptedFile(file)
    }

    /** Encrypts finalized recording [source] atomically into [target], failing closed if encryption is unavailable. */
    @Suppress("ReturnCount")
    fun encryptToFile(
        source: File,
        target: File,
    ): Boolean {
        if (!source.isFile || source.length() !in 1L..MAX_DRAFT_BYTES.toLong()) return false
        val temp = File(target.parentFile, "${target.name}.tmp")
        return try {
            val plaintext =
                source.inputStream().use {
                    dev.ipf.whitenoise.android.media.MediaPipeline
                        .readBoundedBytes(it, MAX_DRAFT_BYTES)
                } ?: return false
            if (plaintext.isEmpty()) return false
            EncryptedFileEnvelope.writeEncryptedFile(
                file = temp,
                plaintext = plaintext,
                keyProvider = keyProvider,
                aad = aadFor(target),
            )
            if (temp.renameTo(target)) {
                true
            } else {
                temp.delete()
                false
            }
        } catch (_: GeneralSecurityException) {
            temp.delete()
            false
        } catch (_: ProviderException) {
            temp.delete()
            false
        } catch (_: IOException) {
            temp.delete()
            false
        }
    }

    /** The chat directory is authenticated. Re-seal a verified take in memory for its new location. */
    fun rewrap(
        source: File,
        target: File,
    ): Boolean {
        val temp = File(target.parentFile, "${target.name}.tmp")
        return runCatching {
            val bytes = readAudioBytes(source) ?: return false
            try {
                EncryptedFileEnvelope.writeEncryptedFile(temp, bytes, keyProvider, aadFor(target))
                temp.renameTo(target)
            } finally {
                bytes.fill(0)
                temp.delete()
            }
        }.getOrDefault(false)
    }

    /** Returns plaintext M4A bytes for [file], decrypting in memory when [file] is an encrypted draft. */
    @Suppress("ReturnCount")
    fun readAudioBytes(file: File): ByteArray? {
        if (!file.isFile) return null
        if (isEncryptedDraft(file)) {
            return EncryptedFileEnvelope.readEncryptedFile(
                file = file,
                maxPlaintextBytes = MAX_DRAFT_BYTES,
                keyProvider = keyProvider,
                aad = aadFor(file),
            )
        }
        if (file.length() !in 1L..MAX_DRAFT_BYTES.toLong()) return null
        return runCatching {
            file.inputStream().use {
                dev.ipf.whitenoise.android.media.MediaPipeline
                    .readBoundedBytes(it, MAX_DRAFT_BYTES)
            }
        }.getOrNull()
    }

    /**
     * Decrypts an encrypted draft into a short-lived private file inside [tempDir] for isolated media worker IPC;
     * callers must close the returned handle immediately after playback or waveform decode ends.
     */
    @Suppress("ReturnCount")
    fun materializeEphemeral(
        source: File,
        tempDir: File,
    ): EphemeralVoiceDraftFile? {
        if (!isEncryptedDraft(source)) return EphemeralVoiceDraftFile(source, deleteOnClose = false)
        val plaintext = readAudioBytes(source) ?: return null
        if (plaintext.isEmpty()) return null
        val temp = File(tempDir, "$EPHEMERAL_PLAYBACK_PREFIX${UUID.randomUUID()}.${VoiceRecorder.FILE_EXTENSION}")
        AttachmentPlaintextCache.protectPublicationFile(temp)
        var handedOff = false
        return try {
            if (!tempDir.isDirectory && !tempDir.mkdirs()) return null
            FileOutputStream(temp).use { output ->
                output.write(plaintext)
            }
            EphemeralVoiceDraftFile(temp, deleteOnClose = true, heldInCache = true).also { handedOff = true }
        } catch (_: IOException) {
            runCatching { temp.delete() }
            null
        } finally {
            if (!handedOff) AttachmentPlaintextCache.unprotectPublicationFile(temp)
        }
    }

    private fun aadFor(file: File): ByteArray {
        val parent = file.parentFile
        val chatDir = parent?.name.orEmpty()
        val accountDir = parent?.parentFile?.name.orEmpty()
        return "voice-draft:v1:$accountDir:$chatDir:${file.name}".toByteArray(Charsets.UTF_8)
    }
}

/**
 * Deletes process-private decrypted voice-draft playback files (`draft-playback-*.m4a`) left behind in
 * `cacheDir/voice_attachments/` after an earlier crash, regardless of age.
 */
internal fun sweepOrphanedVoiceDraftPlaybacks(cacheDir: File) {
    val dir = File(cacheDir, MediaCacheDirs.VOICE)
    if (!dir.isDirectory) return
    val suffix = ".${VoiceRecorder.FILE_EXTENSION}"
    dir.listFiles()?.forEach { entry ->
        if (entry.isFile &&
            entry.name.startsWith(VoiceDraftCipher.EPHEMERAL_PLAYBACK_PREFIX) &&
            entry.name.endsWith(suffix)
        ) {
            AttachmentPlaintextCache.deleteNowOrOnRelease(entry)
        }
    }
}
