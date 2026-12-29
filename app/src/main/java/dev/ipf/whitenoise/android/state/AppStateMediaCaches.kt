package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.AtomicFile
import dev.ipf.whitenoise.android.media.AndroidKeystoreDiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.EnvelopeCacheKeyProvider
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.PersistentDisplayAvatars
import dev.ipf.whitenoise.android.media.PersistentDisplayThumbnails
import dev.ipf.whitenoise.android.media.attachmentCacheAccount
import java.io.File

// Before #2715 this disk cache also held received bytes without a verdict. Reuse only current local
// uploads. Old envelopes stay in the same index for expiry by ciphertext tag, LRU and account wipes.
internal const val LOCAL_UPLOAD_CACHE_NAMESPACE = "local-upload-v2:"

/**
 * Persistent encrypted originals survive process restart behind the in-memory plaintext tier.
 * Their private cache directory is excluded from backups and can be trimmed by Android.
 * Account and media cleanup invalidate this store together with its display derivatives.
 */
internal fun createOriginalMediaCache(
    context: Context,
    onMutation: () -> Unit,
): DiskByteCache =
    DiskByteCache(
        cacheDir = File(context.cacheDir, MediaCacheDirs.ORIGINALS),
        entryNamespace = LOCAL_UPLOAD_CACHE_NAMESPACE,
        maxBytes = DISK_MEDIA_CACHE_MAX_BYTES,
        maxEntryBytes = DISK_MEDIA_CACHE_MAX_ENTRY_BYTES,
        maxInMemoryEntryBytes = MEDIA_PLAINTEXT_CACHE_MAX_ENTRY_BYTES,
        keyProvider =
            envelopeDiskKeys(
                context,
                kekAlias = "whitenoise.decrypted_media_cache.kek.aes_gcm.v1",
                wrappedName = "decrypted_media_dek_v1.bin",
                legacyAlias = AndroidKeystoreDiskByteCacheKeyProvider.KEY_ALIAS,
            ),
        onMutation = onMutation,
        bodyFenceAccount = ::attachmentCacheAccount,
    )

/** Derivatives have their own encrypted namespace and never satisfy original-availability probes. */
internal fun createDisplayThumbnailCache(context: Context): PersistentDisplayThumbnails =
    PersistentDisplayThumbnails(
        DiskByteCache(
            cacheDir = File(context.cacheDir, MediaCacheDirs.DISPLAY_THUMBNAILS),
            maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
            maxEntryBytes = PersistentDisplayThumbnails.MAX_ENTRY_BYTES.toLong(),
            keyProvider =
                envelopeDiskKeys(
                    context,
                    kekAlias = "whitenoise.display_thumbnails.kek.aes_gcm.v1",
                    wrappedName = "display_thumbnails_dek_v1.bin",
                    legacyAlias = "whitenoise.display_thumbnails.aes_gcm.v1",
                ),
            durableSync = false,
        ),
    )

/**
 * Disk-cache entries are sealed with a software key that one Android Keystore key wraps. The Keystore is touched once
 * per process, not once per file header and payload chunk. Entries sealed by the retired per-entry Keystore alias fail
 * authentication under the new key and are deleted by the cache's normal hydration; the old alias is deleted when the
 * new key is first created. A lost or damaged wrapped key likewise only strands entries, which then fail the same way.
 */
internal fun envelopeDiskKeys(
    context: Context,
    kekAlias: String,
    wrappedName: String,
    legacyAlias: String,
): DiskByteCacheKeyProvider {
    val wrappingKey = AndroidKeystoreDiskByteCacheKeyProvider(kekAlias)
    val envelope =
        EnvelopeCacheKeyProvider(
            AtomicFile(File(context.noBackupFilesDir, wrappedName)),
            wrappingKey,
            wrappingKey::delete,
            { true },
            { AndroidKeystoreDiskByteCacheKeyProvider(legacyAlias).delete() },
        )
    return DiskByteCacheKeyProvider(envelope::getOrCreate)
}

internal fun createDisplayAvatarCache(context: Context): PersistentDisplayAvatars {
    val root = File(context.cacheDir, MediaCacheDirs.DISPLAY_AVATARS)
    val wrappingKey = AndroidKeystoreDiskByteCacheKeyProvider("whitenoise.display_avatars.kek.aes_gcm.v1")
    var clearDerivatives: (() -> Boolean)? = null
    val cache =
        PersistentDisplayAvatars(
            root,
            EnvelopeCacheKeyProvider(
                AtomicFile(File(context.noBackupFilesDir, "display_avatars_dek_v1.bin")),
                wrappingKey,
                wrappingKey::delete,
                { clearDerivatives?.invoke() ?: root.deleteRecursively() },
            ),
        )
    clearDerivatives = cache::clearDerivativesForKeyRecovery
    return cache
}
